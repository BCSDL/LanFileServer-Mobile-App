import AVFoundation
import CryptoKit
import CoreGraphics
import Foundation
import ImageIO
import Security
import UniformTypeIdentifiers

/// 只补偿退出全屏时播放器产生的暂停，不改变用户主动暂停或正在播放的状态。
struct FullscreenPlayback {
    private let rate: Float
    private let wasPlaying: Bool

    init(status: AVPlayer.TimeControlStatus, rate: Float, defaultRate: Float) {
        self.wasPlaying = status == .playing
        self.rate = status == .paused ? 0 : (rate > 0 ? rate : defaultRate)
    }

    func resumeRate(after status: AVPlayer.TimeControlStatus, position: Double, duration: Double) -> Float? {
        guard rate > 0, status == .paused, position.isFinite,
              !duration.isFinite || position < duration else { return nil }
        return rate
    }

    /// Only bypass AVPlayer's startup wait for a running stream with data at the playhead.
    func canContinueImmediately(empty: Bool, position: Double, ranges: [CMTimeRange]) -> Bool {
        guard wasPlaying, !empty, position.isFinite else { return false }
        return ranges.contains { range in
            let end = CMTimeRangeGetEnd(range).seconds
            return range.start.seconds <= position && position < end
        }
    }

    @MainActor
    func resume(_ player: AVPlayer, item: AVPlayerItem, allowBuffering: Bool) {
        guard player.currentItem === item, item.status == .readyToPlay else { return }
        let position = player.currentTime().seconds
        guard let rate = resumeRate(after: player.timeControlStatus, position: position,
                                    duration: item.duration.seconds) else { return }
        if canContinueImmediately(empty: item.isPlaybackBufferEmpty, position: position,
                                  ranges: item.loadedTimeRanges.map(\.timeRangeValue)) {
            player.playImmediately(atRate: rate)
        } else if allowBuffering {
            player.rate = rate
        }
    }
}

/// AVKit may call pause() or set rate to zero while returning the same video to its inline view.
/// Keep the audio clock running through just that handoff, never through a close or interruption.
final class PreviewVideoPlayer: AVPlayer, @unchecked Sendable {
    @MainActor private var exit: (() -> Bool)?
    @MainActor private var generation = 0

    @MainActor
    func beginExit(active: @escaping @MainActor () -> Bool) -> Int {
        cancelExit()
        guard let item = currentItem, timeControlStatus == .playing, rate > 0 else { return generation }
        let deadline = ProcessInfo.processInfo.systemUptime + 1
        exit = { [weak self, weak item] in
            guard let self, let item, self.currentItem === item, active(),
                  ProcessInfo.processInfo.systemUptime < deadline,
                  self.timeControlStatus == .playing, item.status == .readyToPlay else { return false }
            let duration = item.duration.seconds
            return !duration.isFinite || self.currentTime().seconds < duration
        }
        return generation
    }

    @MainActor func isCurrentExit(_ id: Int) -> Bool { generation == id }

    @MainActor
    func cancelExit() {
        exit = nil
        generation &+= 1
    }

    private nonisolated func isHandoffPause() -> Bool {
        guard Thread.isMainThread else { return false }
        return MainActor.assumeIsolated {
            guard let check = self.exit else { return false }
            self.exit = nil
            return check()
        }
    }

    nonisolated override func pause() {
        if !isHandoffPause() { super.pause() }
    }

    nonisolated override var rate: Float {
        get { super.rate }
        set {
            if newValue != 0 || !isHandoffPause() { super.rate = newValue }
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
    static func imageCover(data: Data) async throws -> CGImage? {
        try await CoverQueue.shared.run { scaledCover(data) }
    }

    private static func scaledCover(_ data: Data) -> CGImage? {
        guard data.count <= 16 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageIfAbsent: true,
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

    static func cover(url: URL, fileName: String, token: String, fingerprint: String, video: Bool) async throws -> CGImage? {
        try await CoverQueue.shared.run {
            let stream = try MediaStream(url: url, fileName: fileName, token: token, fingerprint: fingerprint, coverOnly: true)
            defer { stream.stop() }
            return try await withTaskCancellationHandler {
                if video {
                    let generator = AVAssetImageGenerator(asset: stream.asset)
                    generator.appliesPreferredTrackTransform = true
                    generator.maximumSize = CGSize(width: 192, height: 192)
                    var fallback: CGImage?
                    for seconds in [0, 1, 3] {
                        try Task.checkCancellation()
                        let time = CMTime(seconds: Double(seconds), preferredTimescale: 600)
                        guard let image = try? await generator.image(at: time).image else { continue }
                        if fallback == nil { fallback = image }
                        if !isDarkFrame(image) { return image }
                    }
                    return fallback
                }
                let fields = try await stream.asset.load(.commonMetadata)
                guard let artwork = fields.first(where: { $0.commonKey == .commonKeyArtwork }),
                      let data = try await artwork.load(.dataValue) else { return nil }
                return scaledCover(data)
            } onCancel: {
                stream.asset.cancelLoading()
                stream.stop()
            }
        }
    }
}
