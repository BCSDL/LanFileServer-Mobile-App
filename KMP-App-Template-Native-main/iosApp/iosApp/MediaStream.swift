import AVFoundation
import CryptoKit
import CoreGraphics
import Foundation
import ImageIO
import Security
import UniformTypeIdentifiers

/// First playback starts as soon as AVFoundation can decode, without changing later buffering policy.
@MainActor
final class VideoPlayback {
    static let speeds: [Float] = [0.5, 1, 1.25, 1.5, 2]
    let player = AVPlayer()
    var onFailure: ((String) -> Void)?
    private var stream: MediaStream?
    private var status: NSKeyValueObservation?
    private var control: NSKeyValueObservation?
    private var failed: NSObjectProtocol?
    private var timeout: Task<Void, Never>?
    private var resumePosition: CMTime = .zero
    private var resumeRate: Float = 1
    private var preparing = false
    private var didStart = false

    func start(url: String, fileName: String, token: String, fingerprint: String) {
        stop()
        do {
            guard let address = URL(string: url) else { throw MediaFailure("播放地址无效") }
            let source = try MediaStream(url: address, fileName: fileName, token: token, fingerprint: fingerprint)
            stream = source
            let item = AVPlayerItem(asset: source.asset)
            preparing = true
            didStart = false
            status = item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
                DispatchQueue.main.async { self?.itemChanged(item) }
            }
            control = player.observe(\.timeControlStatus, options: [.new]) { [weak self, weak item] _, _ in
                DispatchQueue.main.async {
                    guard let self, let item, self.player.currentItem === item, !self.preparing else { return }
                    if self.player.timeControlStatus == .waitingToPlayAtSpecifiedRate {
                        self.watch(item)
                    } else {
                        self.timeout?.cancel()
                    }
                }
            }
            failed = NotificationCenter.default.addObserver(forName: .AVPlayerItemFailedToPlayToEndTime,
                                                             object: item, queue: .main) { [weak self] note in
                let error = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
                DispatchQueue.main.async {
                    guard let self, self.player.currentItem === item else { return }
                    self.fail(error)
                }
            }
            player.replaceCurrentItem(with: item)
            watch(item)
        } catch { fail(error) }
    }

    private func itemChanged(_ item: AVPlayerItem) {
        guard player.currentItem === item else { return }
        if item.status == .failed { fail(item.error); return }
        guard preparing, !didStart, item.status == .readyToPlay else { return }
        didStart = true
        if resumePosition.seconds > 0 {
            player.seek(to: resumePosition) { [weak self] _ in
                DispatchQueue.main.async { self?.begin(item) }
            }
        } else {
            begin(item)
        }
    }

    private func begin(_ item: AVPlayerItem) {
        guard player.currentItem === item, preparing else { return }
        preparing = false
        timeout?.cancel()
        if resumeRate > 0 {
            player.playImmediately(atRate: resumeRate)
            if player.timeControlStatus == .waitingToPlayAtSpecifiedRate { watch(item) }
        }
    }

    private func watch(_ item: AVPlayerItem) {
        timeout?.cancel()
        timeout = Task { @MainActor [weak self, weak item] in
            do { try await Task.sleep(nanoseconds: 20_000_000_000) } catch { return }
            guard let self, let item, self.player.currentItem === item,
                  self.preparing || self.player.timeControlStatus == .waitingToPlayAtSpecifiedRate else { return }
            self.fail(URLError(.timedOut))
        }
    }

    private func fail(_ error: Error?) {
        let message = stream?.lastFailure ?? MediaFailure.describe(error ?? MediaFailure("播放失败"))
        if !preparing, player.currentTime().seconds.isFinite {
            resumePosition = player.currentTime()
            resumeRate = player.rate > 0 ? player.rate : player.defaultRate
        }
        stop()
        onFailure?(message)
    }

    func stop() {
        timeout?.cancel()
        timeout = nil
        status?.invalidate()
        status = nil
        control?.invalidate()
        control = nil
        if let failed { NotificationCenter.default.removeObserver(failed) }
        failed = nil
        preparing = false
        player.pause()
        player.replaceCurrentItem(with: nil)
        stream?.stop()
        stream = nil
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
    private var requestsLeft = 40
    var lastFailure: String? { queue.sync { failure } }

    init(url: URL, fileName: String, token: String, fingerprint: String, coverOnly: Bool = false) throws {
        guard url.scheme == "https", url.host != nil, url.user == nil, url.password == nil,
              !token.isEmpty else { throw MediaFailure("无效的 HTTPS 播放地址或配对信息") }
        remaining = coverOnly ? 8 * 1024 * 1024 : nil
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
        if coverOnly { config.timeoutIntervalForResource = 12 }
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

/// 限制 AVFoundation 取帧并发。静态图片用独立的 ImageIO 路径，不等待视频。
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

/// 一次封面读取只能完成一次。系统取消回调可能迟到或缺失，不能让它持有队列名额。
private final class CoverAttempt: @unchecked Sendable {
    private let lock = NSLock()
    private var waiter: CheckedContinuation<CGImage?, Never>?
    private var finished = false

    func wait(_ start: () -> Void) async -> CGImage? {
        await withCheckedContinuation { continuation in
            lock.lock()
            if finished {
                lock.unlock()
                continuation.resume(returning: nil)
                return
            }
            waiter = continuation
            lock.unlock()
            start()
        }
    }

    func finish(_ image: CGImage?) {
        lock.lock()
        finished = true
        let pending = waiter
        waiter = nil
        lock.unlock()
        pending?.resume(returning: image)
    }
}

extension MediaStream {
    static func imageCover(data: Data) async throws -> CGImage? {
        try Task.checkCancellation()
        return scaledCover(data)
    }

    private static func scaledCover(_ data: Data) -> CGImage? {
        guard data.count <= 16 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 192
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    private static func isDarkFrame(_ image: CGImage) -> Bool {
        var pixels = [UInt8](repeating: 0, count: 64)
        return pixels.withUnsafeMutableBytes { raw in
            guard let context = CGContext(data: raw.baseAddress, width: 8, height: 8, bitsPerComponent: 8,
                bytesPerRow: 8, space: CGColorSpaceCreateDeviceGray(), bitmapInfo: 0) else { return false }
            context.draw(image, in: CGRect(x: 0, y: 0, width: 8, height: 8))
            return raw.allSatisfy { $0 < 22 }
        }
    }

    static func cover(url: URL, fileName: String, token: String, fingerprint: String, video: Bool,
                      timeout: Duration = .seconds(12)) async throws -> CGImage? {
        try await CoverQueue.shared.run {
            let stream = try MediaStream(url: url, fileName: fileName, token: token, fingerprint: fingerprint, coverOnly: true)
            let generator = video ? AVAssetImageGenerator(asset: stream.asset) : nil
            let attempt = CoverAttempt()
            let deadline = Task {
                do { try await Task.sleep(for: timeout) } catch { return }
                attempt.finish(nil)
            }
            defer {
                deadline.cancel()
                stream.stop()
                generator?.cancelAllCGImageGeneration()
                stream.asset.cancelLoading()
            }
            return await withTaskCancellationHandler {
                await attempt.wait {
                    if let generator {
                        generator.appliesPreferredTrackTransform = true
                        generator.maximumSize = CGSize(width: 192, height: 192)
                        requestFrame(generator, attempt: attempt, index: 0, fallback: nil)
                    } else {
                        Task {
                            guard let fields = try? await stream.asset.load(.commonMetadata),
                                  let artwork = fields.first(where: { $0.commonKey == .commonKeyArtwork }),
                                  let data = try? await artwork.load(.dataValue) else {
                                attempt.finish(nil)
                                return
                            }
                            attempt.finish(scaledCover(data))
                        }
                    }
                }
            } onCancel: { attempt.finish(nil) }
        }
    }

    private static func requestFrame(_ generator: AVAssetImageGenerator, attempt: CoverAttempt,
                                     index: Int, fallback: CGImage?) {
        let seconds = [0, 1, 3]
        let time = CMTime(seconds: Double(seconds[index]), preferredTimescale: 600)
        generator.generateCGImageAsynchronously(for: time) { [weak generator, weak attempt] image, _, error in
            guard let attempt else { return }
            if let image, !isDarkFrame(image) {
                attempt.finish(image)
            } else if error == nil, index + 1 < seconds.count, let generator {
                requestFrame(generator, attempt: attempt, index: index + 1, fallback: fallback ?? image)
            } else {
                attempt.finish(fallback ?? image)
            }
        }
    }
}
