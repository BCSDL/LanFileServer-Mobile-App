import AVFoundation
import CryptoKit
import Foundation
import ImageIO
import Network
import Security
import UniformTypeIdentifiers

struct MediaTracks: Decodable {
    struct Track: Decodable, Identifiable {
        let id: String
        let label: String
    }
    let revision: String
    let audio: [Track]
    let subtitles: [Track]
    let subtitleOffsetLimitMs: Int?
}

/// AVPlayer 原生 HLS 不经过文件的 resourceLoader。仅向本机随机路径提供本会话的清单和数字分段。
final class CompatibleMedia: @unchecked Sendable {
    private let listener: NWListener
    private let session: URLSession
    private let endpoint: URL
    private let token: String
    private let route = "/" + UUID().uuidString + "/"
    private let queue = DispatchQueue(label: "com.bcsdl.lanfileserver.hls")
    private var connections: [ObjectIdentifier: NWConnection] = [:]
    private var stopped = false
    private var remote: URL?
    private(set) var mode = ""

    init(url: URL, token: String, fingerprint: String) throws {
        guard url.scheme == "https", url.host != nil, url.user == nil, url.password == nil,
              url.path.hasSuffix("/api/stream"), !token.isEmpty else { throw MediaFailure("配对地址无效") }
        self.token = token
        endpoint = url
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: params)
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpShouldSetCookies = false
        config.timeoutIntervalForRequest = 45
        config.timeoutIntervalForResource = 55
        session = URLSession(configuration: config, delegate: PairedFileSession(url: url, fingerprint: fingerprint),
                             delegateQueue: nil)
    }

    private func request(_ url: URL, _ method: String) -> URLRequest {
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        return req
    }

    func tracks() async throws -> MediaTracks {
        guard var parts = URLComponents(url: endpoint, resolvingAgainstBaseURL: false) else { throw MediaFailure("地址无效") }
        parts.path = String(parts.path.dropLast("stream".count)) + "media/tracks"
        guard let url = parts.url else { throw MediaFailure("轨道地址无效") }
        let (data, response) = try await session.data(for: request(url, "GET"))
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw MediaFailure("无法获取轨道") }
        return try JSONDecoder().decode(MediaTracks.self, from: data)
    }

    func open(height: Int, force: Bool, audio: Int? = nil, subtitle: String = "", revision: String = "",
              subtitleOffsetMs: Int = 0) async throws -> URL {
        var parts = URLComponents(url: endpoint, resolvingAgainstBaseURL: false)!
        parts.path = String(parts.path.dropLast("stream".count)) + "media/start"
        // 保留原文件路径中的 %2B，不能让表单解码把加号当作空格。
        var options = "&height=\(height)&force=\(force)"
        if let audio { options += "&audio=\(audio)" }
        if subtitleOffsetMs != 0 {
            guard !subtitle.isEmpty, (-30000...30000).contains(subtitleOffsetMs) else {
                throw MediaFailure("字幕偏移超出范围")
            }
            options += "&subtitleOffsetMs=\(subtitleOffsetMs)"
        }
        if !subtitle.isEmpty || audio != nil {
            guard revision.count == 32, revision.allSatisfy({ $0.isHexDigit }),
                  subtitle.isEmpty || subtitle.range(of: #"^[sf][0-9a-f]{1,32}$"#, options: .regularExpression) != nil else {
                throw MediaFailure("请重新加载轨道")
            }
            options += "&revision=\(revision)&subtitle=\(subtitle)"
        }
        parts.percentEncodedQuery = (parts.percentEncodedQuery ?? "") + options
        guard let start = parts.url else { throw MediaFailure("兼容播放地址无效") }
        let (data, response) = try await session.data(for: request(start, "POST"))
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard code == 200 else {
            switch code {
            case 401, 403: throw MediaFailure("配对失效或没有读取权限")
            case 429: throw MediaFailure("服务器正在处理其他媒体，请稍后再试")
            case 404, 503: throw MediaFailure("服务器未启用兼容播放，可下载原文件")
            case 409: throw MediaFailure("文件或轨道已变化，请重新打开")
            case 400, 422: throw MediaFailure("无法使用所选轨道，请换一条或关闭字幕")
            default: throw MediaFailure("服务器无法转换此媒体（\(code)）")
            }
        }
        struct Info: Decodable {
            let id: String
            let mode: String
            let audio: Int?
            let subtitle: String?
            let subtitleOffsetMs: Int?
        }
        let result = try JSONDecoder().decode(Info.self, from: data)
        guard (audio == nil || result.audio == audio), subtitle.isEmpty || result.subtitle == subtitle,
              (result.subtitleOffsetMs ?? 0) == subtitleOffsetMs else {
            throw MediaFailure("服务端没有确认所选轨道")
        }
        guard result.id.count == 32, result.id.allSatisfy({ $0.isHexDigit }) else { throw MediaFailure("会话无效") }
        parts.query = nil
        parts.path = String(parts.path.dropLast(5)) + result.id
        let resource = parts.url!
        mode = result.mode
        return try await withCheckedThrowingContinuation { continuation in
            queue.async { [self] in
                if stopped {
                    continuation.resume(throwing: CancellationError())
                    return
                }
                remote = resource
                var pending = true
                listener.stateUpdateHandler = { [weak self] state in
                    guard pending else { return }
                    switch state {
                    case .ready:
                        pending = false
                        if let self, let port = self.listener.port,
                           let url = URL(string: "http://127.0.0.1:\(port.rawValue)\(self.route)index.m3u8") {
                            continuation.resume(returning: url)
                        } else { continuation.resume(throwing: CancellationError()) }
                    case .failed, .cancelled, .waiting:
                        pending = false
                        continuation.resume(throwing: MediaFailure("无法启动本机播放器"))
                    default: break
                    }
                }
                listener.newConnectionHandler = { [weak self] client in
                    guard let self, self.connections.count < 12 else { client.cancel(); return }
                    let key = ObjectIdentifier(client)
                    self.connections[key] = client
                    client.start(queue: self.queue)
                    self.receive(client, Data())
                    self.queue.asyncAfter(deadline: .now() + 60) { [weak self, weak client] in
                        if let client { self?.finish(client) }
                    }
                }
                listener.start(queue: queue)
            }
        }
    }

    private func finish(_ client: NWConnection) {
        connections.removeValue(forKey: ObjectIdentifier(client))
        client.cancel()
    }

    private func receive(_ client: NWConnection, _ prefix: Data) {
        client.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, done, error in
            guard let self, let data, prefix.count + data.count < 16384, let remote = self.remote else {
                client.cancel()
                return
            }
            let bytes = prefix + data
            let header = String(decoding: bytes, as: UTF8.self)
            if !header.contains("\r\n\r\n") {
                if done || error != nil { self.finish(client) } else { self.receive(client, bytes) }
                return
            }
            let args = header.split(whereSeparator: \.isNewline).first?.split(separator: " ") ?? []
            guard args.count >= 2, args[0] == "GET" || args[0] == "HEAD", args[1].hasPrefix(self.route) else {
                self.finish(client); return
            }
            let part = String(args[1].dropFirst(self.route.count))
            let playlist = part == "index.m3u8"
            guard playlist || part.range(of: #"^[0-9]{1,7}\.ts$"#, options: .regularExpression) != nil else {
                self.finish(client); return
            }
            let req = self.request(remote.appendingPathComponent(part), "GET")
            let head = args[0] == "HEAD"
            self.session.dataTask(with: req) { [weak self] body, response, _ in
                guard let self else { client.cancel(); return }
                var ok = (response as? HTTPURLResponse)?.statusCode == 200 && body != nil
                var data = body ?? Data()
                if playlist {
                    // 不向系统播放器转发任意第三方 URL、密钥或嵌套播放列表。
                    ok = ok && Self.validManifest(data)
                }
                if !ok { data = Data() }
                let type = playlist ? "application/vnd.apple.mpegurl" : "video/mp2t"
                let status = ok ? "200 OK" : "502 Bad Gateway"
                var reply = Data("HTTP/1.1 \(status)\r\nContent-Type: \(type)\r\nContent-Length: \(data.count)\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".utf8)
                if !head { reply.append(data) }
                client.send(content: reply, completion: .contentProcessed { _ in self.finish(client) })
            }.resume()
        }
    }

    static func validManifest(_ bytes: Data) -> Bool {
        guard let text = String(data: bytes, encoding: .utf8), text.hasPrefix("#EXTM3U\n") else { return false }
        return text.split(whereSeparator: \.isNewline).allSatisfy { line in
            line == "#EXTM3U" || line == "#EXT-X-ENDLIST" || line == "#EXT-X-PLAYLIST-TYPE:VOD" || line == "#EXT-X-DISCONTINUITY" ||
            line.range(of: #"^(#EXT-X-(VERSION|TARGETDURATION|MEDIA-SEQUENCE):[0-9]+|#EXTINF:[0-9.]+,|[0-9]{1,7}\.ts)$"#,
                       options: .regularExpression) != nil
        }
    }

    func stop() {
        queue.async { [self] in
            guard !stopped else { return }
            stopped = true
            listener.cancel()
            connections.values.forEach { $0.cancel() }
            connections.removeAll()
            if let remote {
                session.dataTask(with: request(remote, "DELETE")).resume()
                session.finishTasksAndInvalidate()
            } else { session.invalidateAndCancel() }
        }
    }
}

/// 配对时有指纹就必须匹配；正式证书使用系统信任链。文件读取不跟随重定向。
final class PairedFileSession: NSObject, URLSessionTaskDelegate {
    private let fingerprint: String
    private let origin: URL

    init(url: URL, fingerprint: String) {
        origin = url
        self.fingerprint = fingerprint.replacingOccurrences(of: ":", with: "")
            .filter { !$0.isWhitespace }.lowercased()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust, !fingerprint.isEmpty else {
            completionHandler(.performDefaultHandling, nil)
            return
        }
        guard origin.scheme == "https", origin.host?.lowercased() == space.host.lowercased(),
              (origin.port ?? 443) == space.port, let trust = space.serverTrust,
              let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              let certificate = chain.first else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        let actual = SHA256.hash(data: SecCertificateCopyData(certificate) as Data)
            .map { String(format: "%02x", $0) }.joined()
        guard actual == fingerprint else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }
}

struct MediaFailure: LocalizedError {
    let message: String
    var errorDescription: String? { message }
    init(_ message: String) { self.message = message }

    static func describe(_ error: Error) -> String {
        if let failure = error as? MediaFailure { return failure.message }
        guard let urlError = error as? URLError else {
            return "无法解码此媒体，请检查文件或下载后用其他播放器打开"
        }
        switch urlError.code {
        case .timedOut: return "缓冲超时，请检查局域网连接"
        case .serverCertificateUntrusted, .secureConnectionFailed, .userCancelledAuthentication,
             .serverCertificateHasBadDate, .serverCertificateHasUnknownRoot, .cancelled:
            return "HTTPS 验证失败，请核对服务器证书和配对信息"
        default: return "无法读取媒体，请检查局域网和服务器连接"
        }
    }
}

/// AVFoundation 只看到本地虚拟 URL。真正的网络请求固定到已配对的单个 HTTPS 文件。
/// AVFoundation 读取与 URLSession 回调共用专有串行队列，避免解码或 UI 阻塞网络回调。
final class MediaStream: NSObject, AVAssetResourceLoaderDelegate, URLSessionDataDelegate {
    private final class Read {
        let loading: AVAssetResourceLoadingRequest
        let start: Int64
        let end: Int64?
        var received: Int64 = 0
        var expected: Int64 = 0

        init(_ loading: AVAssetResourceLoadingRequest, start: Int64, end: Int64?) {
            self.loading = loading
            self.start = start
            self.end = end
        }
    }

    let asset: AVURLAsset
    private let request: URLRequest
    private let contentType: String
    private let security: PairedFileSession
    private let queue = DispatchQueue(label: "com.bcsdl.lanfileserver.media")
    private var session: URLSession?
    private var reads: [URLSessionTask: Read] = [:]
    private var length: Int64?
    private var etag: String?
    private var failure: String?
    private var remaining: Int64?
    private var requestsLeft = 16
    var lastFailure: String? { queue.sync { failure } }

    init(url: URL, fileName: String, token: String, fingerprint: String, coverOnly: Bool = false) throws {
        guard url.scheme == "https", url.host != nil, url.user == nil, url.password == nil,
              !token.isEmpty else { throw MediaFailure("无效的 HTTPS 播放地址或配对信息") }
        remaining = coverOnly ? 2 * 1024 * 1024 : nil
        let ext = (fileName as NSString).pathExtension.lowercased()
        let local = URL(string: "lanmedia://preview/item")!.appendingPathExtension(ext)
        asset = AVURLAsset(url: local)
        contentType = UTType(filenameExtension: ext)?.identifier ?? UTType.data.identifier
        var template = URLRequest(url: url)
        template.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        template.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        request = template
        security = PairedFileSession(url: url, fingerprint: fingerprint)
        super.init()
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpShouldSetCookies = false
        config.timeoutIntervalForRequest = coverOnly ? 4 : 15
        if coverOnly { config.timeoutIntervalForResource = 7 }
        let callbacks = OperationQueue()
        callbacks.maxConcurrentOperationCount = 1
        callbacks.underlyingQueue = queue
        session = URLSession(configuration: config, delegate: self, delegateQueue: callbacks)
        asset.resourceLoader.setDelegate(self, queue: queue)
    }

    func stop() {
        asset.resourceLoader.setDelegate(nil, queue: nil)
        queue.async {
            self.reads.removeAll()
            self.session?.invalidateAndCancel()
            self.session = nil
        }
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        security.urlSession(session, didReceive: challenge, completionHandler: completionHandler)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader,
                        shouldWaitForLoadingOfRequestedResource loading: AVAssetResourceLoadingRequest) -> Bool {
        guard let session, loading.request.url == asset.url else { return false }
        let start: Int64
        var end: Int64?
        if loading.contentInformationRequest != nil {
            // 探测只需总长度、媒体类型和分段能力，不把前两个字节当成播放数据。
            start = 0
            end = 1
        } else if let data = loading.dataRequest {
            start = max(data.currentOffset, data.requestedOffset)
            let (limit, overflow) = data.requestedOffset.addingReportingOverflow(Int64(data.requestedLength))
            guard start >= 0, data.requestsAllDataToEndOfResource || (!overflow && limit > start) else {
                return false
            }
            if let length, start >= length {
                loading.finishLoading()
                return true
            }
            end = data.requestsAllDataToEndOfResource ? nil : limit - 1
        } else { return false }

        // 封面探测可能要求从当前位置一直读到 EOF；在发起请求前限制网络字节数。
        if let budget = remaining {
            guard budget > 0, requestsLeft > 0, start <= Int64.max - budget else {
                loading.finishLoading(with: MediaFailure("已达到封面读取上限"))
                return true
            }
            let upper = min(end ?? Int64.max, start + min(1_048_576, budget) - 1, (length ?? Int64.max) - 1)
            guard upper >= start else { return false }
            remaining = budget - (upper - start + 1)
            requestsLeft -= 1
            end = upper
        }
        var part = request
        part.setValue("bytes=\(start)-\(end.map(String.init) ?? "")", forHTTPHeaderField: "Range")
        if let etag { part.setValue(etag, forHTTPHeaderField: "If-Range") }
        let task = session.dataTask(with: part)
        reads[task] = Read(loading, start: start, end: end)
        task.resume()
        return true
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader, didCancel loading: AVAssetResourceLoadingRequest) {
        guard let task = reads.first(where: { $0.value.loading === loading })?.key else { return }
        reads.removeValue(forKey: task)
        task.cancel()
    }

    private func validate(_ response: HTTPURLResponse, read: Read) throws {
        switch response.statusCode {
        case 206: break
        case 401: throw MediaFailure("配对已失效，请重新配对")
        case 403: throw MediaFailure("没有此文件的读取权限")
        case 400, 404, 416: throw MediaFailure("文件或共享路径已变化，请刷新目录")
        case 429: throw MediaFailure("当前传输任务较多，请稍后重试")
        case 200: throw MediaFailure("文件已变化或服务器未按分段响应，请刷新目录")
        default: throw MediaFailure("媒体读取失败（HTTP \(response.statusCode)）")
        }
        let parts = response.value(forHTTPHeaderField: "Content-Range")?.split(separator: "/")
        let tag = response.value(forHTTPHeaderField: "ETag")
        guard let parts, parts.count == 2, let total = Int64(parts[1]), total > read.start,
              length == nil || total == length, etag == nil || tag == etag else {
            throw MediaFailure("文件长度或版本已变化，请刷新目录")
        }
        let last = min(read.end ?? (total - 1), total - 1)
        guard parts[0] == "bytes \(read.start)-\(last)" else {
            throw MediaFailure("服务器返回了不匹配的媒体范围")
        }
        read.expected = last - read.start + 1
        length = total
        etag = tag
        if let info = read.loading.contentInformationRequest {
            info.contentType = contentType
            info.contentLength = total
            info.isByteRangeAccessSupported = true
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let read = reads[dataTask], let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            return
        }
        do {
            try validate(http, read: read)
            completionHandler(.allow)
        } catch {
            finish(dataTask, error: error)
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let read = reads[dataTask], !read.loading.isCancelled else { return }
        guard data.count <= read.expected - read.received else {
            finish(dataTask, error: MediaFailure("媒体数据超出请求范围"))
            dataTask.cancel()
            return
        }
        read.received += Int64(data.count)
        if read.loading.contentInformationRequest == nil { read.loading.dataRequest?.respond(with: data) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        finish(task, error: error)
    }

    private func finish(_ task: URLSessionTask, error: Error?) {
        guard let read = reads.removeValue(forKey: task), !read.loading.isCancelled else { return }
        if let error = error ?? (read.received != read.expected ? URLError(.networkConnectionLost) : nil) {
            failure = MediaFailure.describe(error)
            read.loading.finishLoading(with: error)
        } else {
            read.loading.finishLoading()
        }
    }
}

/// 预览行不持久化图片或配对凭据；最多同时运行两个媒体解码器。
private actor CoverQueue {
    static let shared = CoverQueue()
    private var active = 0

    func run(_ work: () async throws -> CGImage?) async throws -> CGImage? {
        while active >= 2 { try await Task.sleep(nanoseconds: 60_000_000) }
        try Task.checkCancellation()
        active += 1
        defer { active -= 1 }
        return try await work()
    }
}

extension MediaStream {
    static func cover(url: URL, fileName: String, token: String, fingerprint: String, video: Bool) async throws -> CGImage? {
        try await CoverQueue.shared.run {
            let stream = try MediaStream(url: url, fileName: fileName, token: token, fingerprint: fingerprint, coverOnly: true)
            defer { stream.stop() }
            return try await withTaskCancellationHandler {
                if video {
                    let generator = AVAssetImageGenerator(asset: stream.asset)
                    generator.appliesPreferredTrackTransform = true
                    generator.maximumSize = CGSize(width: 192, height: 192)
                    return try await generator.image(at: .zero).image
                }
                let fields = try await stream.asset.load(.commonMetadata)
                guard let artwork = fields.first(where: { $0.commonKey == .commonKeyArtwork }),
                      let data = try await artwork.load(.dataValue), data.count <= 2_097_152,
                      let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
                let options: [CFString: Any] = [
                    kCGImageSourceCreateThumbnailFromImageAlways: true,
                    kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceThumbnailMaxPixelSize: 192
                ]
                return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
            } onCancel: {
                stream.asset.cancelLoading()
                stream.stop()
            }
        }
    }
}
