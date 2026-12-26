import AVFoundation
import AudioToolbox
import CryptoKit
import CoreGraphics
import Foundation
import ImageIO
import MediaToolbox
import Security
import UniformTypeIdentifiers

/// 用单调时钟与实际播放时间判断停滞。缓冲字节增加或界面显示播放中都不代表时间轴前进。
struct PlaybackProgress {
    enum Action { case none, resume, reposition, fail }
    private var lastTime: Double?
    private var since = 0.0
    private var resumed = false
    private var repositioned = false

    func isStationary(at time: Double) -> Bool {
        guard let lastTime else { return false }
        return abs(time - lastTime) < 0.04
    }

    mutating func sample(now: Double, time: Double, active: Bool, ahead: Double,
                         idle: Bool = false) -> Action {
        guard active, time.isFinite else { self = Self(); return .none }
        guard isStationary(at: time) else {
            self = Self()
            lastTime = time
            since = now
            return .none
        }
        let elapsed = now - since
        if elapsed >= 20 { return .fail }
        // 播放器停止索取字节时不等网络超时。正在收数据时留给播放器更多时间。
        if elapsed >= (idle ? 1.25 : 5), !repositioned {
            repositioned = true
            return .reposition
        }
        if elapsed >= 0.5, !resumed, !repositioned, ahead >= 0.4 {
            resumed = true
            return .resume
        }
        return .none
    }
}

/// 单轨 AAC 在 iPad 倍速播放时可能出现画面正常、声音不再输出的情况。
/// 起播前固定走 AVFoundation 的音频混合路径；不在切速时更换音轨或重建播放器。
enum PlaybackAudio {
    static func supports(format: AudioFormatID, channels: UInt32) -> Bool {
        format == kAudioFormatMPEG4AAC && channels == 2
    }

    static func mix(for asset: AVURLAsset) async -> AVAudioMix? {
        guard ["mp4", "mov", "m4v"].contains(asset.url.pathExtension.lowercased()),
              let tracks = try? await asset.loadTracks(withMediaType: .audio), tracks.count == 1,
              let track = tracks.first, !Task.isCancelled,
              let formats = try? await track.load(.formatDescriptions), !formats.isEmpty,
              formats.allSatisfy({ description in
                  guard let info = CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointee
                  else { return false }
                  return supports(format: info.mFormatID, channels: info.mChannelsPerFrame)
              }), !Task.isCancelled else { return nil }

        // 实时线程原样传递音频帧和结束标志。零振幅是正常媒体内容，不能用来触发跳转。
        var callbacks = MTAudioProcessingTapCallbacks(
            version: kMTAudioProcessingTapCallbacksVersion_0, clientInfo: nil,
            init: nil, finalize: nil, prepare: nil, unprepare: nil,
            process: { tap, frames, _, buffers, count, flags in
                var range = CMTimeRange.invalid
                count.pointee = 0
                let status = MTAudioProcessingTapGetSourceAudio(tap, frames, buffers, flags, &range, count)
                if status != noErr { count.pointee = 0 }
                #if MEDIA_PLAYBACK_CHECK
                ToneCheck.record(buffers, frames: count.pointee, range: range, status: status)
                #endif
            })
        var tap: MTAudioProcessingTap?
        guard MTAudioProcessingTapCreate(kCFAllocatorDefault, &callbacks,
                                        kMTAudioProcessingTapCreationFlag_PostEffects, &tap) == noErr,
              let tap else { return nil }
        let input = AVMutableAudioMixInputParameters(track: track)
        input.audioTapProcessor = tap
        let mix = AVMutableAudioMix()
        mix.inputParameters = [input]
        return mix
    }
}

/// 首帧继续立即播放。在起播后限制正片预读跨度，避免 AVFoundation 远端探读挤掉另一轨。
@MainActor
final class VideoPlayback {
    static let speeds: [Float] = [0.5, 1, 1.25, 1.5, 2]
    let player = AVPlayer()
    private let watchInterval: UInt64

    init(watchInterval: UInt64 = 20_000_000_000) {
        self.watchInterval = watchInterval
    }

    var onFailure: ((String) -> Void)?
    private var stream: MediaStream?
    var usesInterleavedIndex: Bool { stream?.usesInterleavedIndex == true }
    private var status: NSKeyValueObservation?
    private var control: NSKeyValueObservation?
    private var failed: NSObjectProtocol?
    private var jumped: NSObjectProtocol?
    private var loadingAudio: Task<Void, Never>?
    private var timeout: Task<Void, Never>?
    private var clockMonitor: Task<Void, Never>?
    private var resumePosition: CMTime = .zero
    private var resumeRate: Float = 1
    private var preparing = false
    private var didStart = false

    func start(url: String, fileName: String, token: String, fingerprint: String) {
        stop()
        do {
            guard let address = URL(string: url) else { throw MediaFailure("播放地址无效") }
            let source = try MediaStream(url: address, fileName: fileName, token: token, fingerprint: fingerprint, readAhead: true)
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
            jumped = NotificationCenter.default.addObserver(forName: .AVPlayerItemTimeJumped,
                                                            object: item, queue: .main) { [weak source] _ in
                source?.resetReadHeads()
            }
            watch(item)
        } catch { fail(error) }
    }

    private func itemChanged(_ item: AVPlayerItem) {
        guard player.currentItem === item else { return }
        if item.status == .failed { fail(item.error); return }
        guard preparing, !didStart, item.status == .readyToPlay, let stream else { return }
        didStart = true
        // 保留原有装载顺序，让读取器和画面输出先就绪；不额外提前探测远端音轨。
        loadingAudio = Task { @MainActor [weak self] in
            let mix = await PlaybackAudio.mix(for: stream.asset)
            guard !Task.isCancelled, let self, self.player.currentItem === item else { return }
            self.loadingAudio = nil
            if let mix { item.audioMix = mix }
            self.startPrepared(item)
        }
    }

    private func startPrepared(_ item: AVPlayerItem) {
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
            // 这是播放中的目标而非起播门槛。以 40 Mbps 计，12 秒约为 60 MB。
            item.preferredForwardBufferDuration = 12
            monitorProgress(item)
            if player.timeControlStatus == .waitingToPlayAtSpecifiedRate { watch(item) }
        }
    }

    /// 时间轴改变会重置计时；暂停、外部投屏或接近片尾时不主动接管播放。
    private func monitorProgress(_ item: AVPlayerItem) {
        clockMonitor?.cancel()
        clockMonitor = Task { @MainActor [weak self, weak item] in
            var progress = PlaybackProgress()
            while !Task.isCancelled {
                do { try await Task.sleep(nanoseconds: 250_000_000) } catch { return }
                guard let self, let item, self.player.currentItem === item else { return }
                let player = self.player
                let position = player.currentTime()
                let rate = player.rate > 0 ? player.rate : player.defaultRate
                let active = player.timeControlStatus != .paused && rate > 0 &&
                    !player.isExternalPlaybackActive && item.status == .readyToPlay &&
                    position.seconds >= 0 && item.duration.seconds - position.seconds > 0.15
                let now = ProcessInfo.processInfo.systemUptime
                guard progress.isStationary(at: position.seconds), active else {
                    _ = progress.sample(now: now, time: position.seconds, active: active, ahead: 0)
                    continue
                }
                let ahead = item.loadedTimeRanges.map(\.timeRangeValue)
                    .filter { CMTimeRangeContainsTime($0, time: position) }
                    .map { $0.end.seconds - position.seconds }.max() ?? 0
                let idle = self.stream?.hasNoDemand == true
                switch progress.sample(now: now, time: position.seconds, active: active, ahead: ahead, idle: idle) {
                case .none: break
                case .resume:
                    player.playImmediately(atRate: rate)
                case .reposition:
                    // 只重建当前位置的解复用请求，不跳帧、不重建认证会话、不在异步回调中强制播放。
                    self.stream?.resetReadHeads()
                    player.seek(to: position, toleranceBefore: .zero, toleranceAfter: .zero) { _ in }
                case .fail:
                    self.fail(MediaFailure("播放进度停滞，请重试或下载原文件播放"))
                    return
                }
            }
        }
    }

    private func watch(_ item: AVPlayerItem) {
        timeout?.cancel()
        let initial = stream?.deliveredBytes
        let delay = watchInterval
        timeout = Task { @MainActor [weak self, weak item] in
            var previous = initial
            // 只在读取停滞时提前报超时；即使数据在流动，最长也不无限等待。
            for interval in 1...3 {
                do { try await Task.sleep(nanoseconds: delay) } catch { return }
                guard !Task.isCancelled, let self, let item, self.player.currentItem === item,
                      self.preparing || self.player.timeControlStatus == .waitingToPlayAtSpecifiedRate else { return }
                let progress = self.stream?.deliveredBytes
                if progress == previous || interval == 3 {
                    self.fail(URLError(.timedOut))
                    return
                }
                previous = progress
            }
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
        loadingAudio?.cancel()
        loadingAudio = nil
        clockMonitor?.cancel()
        clockMonitor = nil
        timeout?.cancel()
        timeout = nil
        status?.invalidate()
        status = nil
        control?.invalidate()
        control = nil
        if let failed { NotificationCenter.default.removeObserver(failed) }
        failed = nil
        if let jumped { NotificationCenter.default.removeObserver(jumped) }
        jumped = nil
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

/// 仅合并本次会话已读取的半开区间，供预读和重读调度使用，不保存内容。
struct MediaByteRanges {
    private var intervals: [Range<Int64>] = []

    func contains(_ offset: Int64) -> Bool {
        intervals.contains { $0.contains(offset) }
    }

    mutating func add(_ start: Int64, _ length: Int64) {
        guard length > 0 else { return }
        var lo = start, hi = start + length
        let index = intervals.firstIndex { $0.upperBound >= lo } ?? intervals.count
        while index < intervals.count, intervals[index].lowerBound <= hi {
            let span = intervals.remove(at: index)
            lo = min(lo, span.lowerBound)
            hi = max(hi, span.upperBound)
        }
        intervals.insert(lo..<hi, at: index)
    }
}

/// 按读头的前沿保护连续块。重复的开放尾请求会往回读几十 MiB，不能把前沿一起往回移。
struct MediaReadPlan {
    static let block: Int64 = 4 * 1024 * 1024
    private(set) var heads: [Int64] = []
    private(set) var revisiting = false
    private var constrained = false
    private let memory: UInt64

    init(memory: UInt64 = ProcessInfo.processInfo.physicalMemory) {
        self.memory = memory
    }

    var slots: Int {
        guard !constrained else { return 8 }
        guard revisiting else { return heads.count > 1 ? 16 : 8 }
        // 上限包含未完成的预读块，冷启动和普通单向读取不预分配大缓存。
        if memory < 3_000_000_000 { return 20 }
        if memory < 4_000_000_000 { return 28 }
        return 40
    }

    mutating func visit(_ start: Int64, refetch: Bool = false) {
        if refetch { revisiting = true }
        if heads.first == start { return }
        let closest = heads.indices.min { abs(heads[$0] - start) < abs(heads[$1] - start) }
        // 回读可能跨几十 MiB；向前顺读则只会走到当前窗口或紧邻窗口。
        // 不能用回读容差吞掉另一条轨的起点，否则旧前沿会在两轨切换时被反复淘汰。
        if let i = closest, (-(20 * Self.block)...(2 * Self.block)).contains(start - heads[i]) {
            let previous = heads.remove(at: i)
            heads.insert(max(previous, start), at: 0)
        } else {
            heads.insert(start, at: 0)
            if heads.count > 2 { heads.removeLast() }
        }
    }

    func protects(_ start: Int64) -> Bool {
        let behind = Int64(max(1, slots / 2 - 2)) * Self.block
        return heads.contains { start >= $0 - behind && start <= $0 + Self.block }
    }

    // 只给新发起的重复探测两轮取消机会。持续读取几十 MiB 时不能逐片等待定时器。
    static func paceReplay(openEnded: Bool, repeated: Bool, advanced: Int64, remaining: Int64) -> Bool {
        openEnded && repeated && advanced < 128 * 1024 && remaining > 1024 * 1024
    }

    mutating func reduceMemory() {
        constrained = true
    }

    mutating func resetHeads() { heads.removeAll() }
}

/// 单会话匿名文件，按完整块复用固定槽。仅在独立串行 I/O 队列上读写，绝不跨文件或跨重试。
final class MediaScratch {
    static let capacity = 64
    private var file: FileHandle?
    private var failed = false
    private var slots: [Int64: UInt64] = [:]
    private var order: [Int64] = []

    static func permits(_ response: HTTPURLResponse, eligible: Bool) -> Bool {
        eligible && response.statusCode == 206 &&
            response.value(forHTTPHeaderField: "ETag")?.hasPrefix("\"") == true &&
            response.value(forHTTPHeaderField: "X-LFS-Session-Cache") == "allow"
    }

    private func open() throws -> FileHandle {
        if let file { return file }
        let fs = FileManager.default
        let dir = fs.temporaryDirectory
        guard fs.fileExists(atPath: dir.path),
              let free = try fs.attributesOfFileSystem(forPath: dir.path)[.systemFreeSize] as? NSNumber,
              free.int64Value > 512 * 1024 * 1024 else { throw CocoaError(.fileWriteOutOfSpace) }
        let url = dir.appendingPathComponent(UUID().uuidString)
        var attributes: [FileAttributeKey: Any] = [.posixPermissions: 0o600]
        #if os(iOS)
        attributes[.protectionKey] = FileProtectionType.complete
        #endif
        guard fs.createFile(atPath: url.path, contents: nil, attributes: attributes) else {
            throw CocoaError(.fileWriteUnknown)
        }
        do {
            let handle = try FileHandle(forUpdating: url)
            // 先解链再写第一字节；进程意外退出也不留下可重新打开的媒体文件。
            try fs.removeItem(at: url)
            file = handle
            return handle
        } catch {
            try? fs.removeItem(at: url)
            throw error
        }
    }

    func save(_ bytes: Data, at start: Int64) {
        let block = Int(MediaReadPlan.block)
        guard !failed, start >= 0, start % Int64(block) == 0,
              bytes.count == block || bytes.count == 2 * block else { return }
        do {
            let handle = try open()
            for offset in stride(from: 0, to: bytes.count, by: block) {
                let key = start + Int64(offset)
                guard slots[key] == nil else { continue }
                let slot: UInt64
                if order.count == Self.capacity {
                    let oldest = order.removeFirst()
                    guard let reuse = slots.removeValue(forKey: oldest) else { return }
                    slot = reuse
                } else {
                    slot = UInt64(order.count * block)
                }
                try handle.seek(toOffset: slot)
                let first = bytes.startIndex + offset
                try handle.write(contentsOf: bytes[first..<(first + block)])
                order.append(key)
                slots[key] = slot
            }
        } catch { disable() }
    }

    func take(_ start: Int64) -> Data? {
        guard let file, let slot = slots[start] else { return nil }
        do {
            try file.seek(toOffset: slot)
            guard let bytes = try file.read(upToCount: Int(MediaReadPlan.block)),
                  bytes.count == Int(MediaReadPlan.block) else { disable(); return nil }
            order.removeAll { $0 == start }
            order.append(start)
            return bytes
        } catch { disable(); return nil }
    }

    private func disable() {
        failed = true
        file = nil
        order.removeAll()
        slots.removeAll()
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
        var probe: Data?
        var header: InterleavedMP4.Header?
        var retries = 0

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
    private let queue = DispatchQueue(label: "com.bcsdl.lanfileserver.media", qos: .userInitiated)
    private var session: URLSession?
    private var reads: [URLSessionTask: Read] = [:]
    private var length: Int64?
    private var layout: InterleavedMP4?
    private var layoutUndecided: Bool
    private var detecting: AVAssetResourceLoadingRequest?
    private var waiting: [AVAssetResourceLoadingRequest] = []
    var usesInterleavedIndex: Bool { queue.sync { layout != nil } }
    private var etag: String?
    private var failure: String?
    private var delivered: Int64 = 0
    private var receivedRanges = MediaByteRanges()
    private var deliveredRanges = MediaByteRanges()
    private var nextTurn: [ObjectIdentifier: TimeInterval] = [:]
    var deliveredBytes: Int64 { queue.sync { delivered } }
    var hasNoDemand: Bool { queue.sync { pending.isEmpty && reads.isEmpty } }
    // 读取窗口只属于当前播放会话，回读块仅按授权写入会话临时缓存。
    private var windows: [Window] = []
    private var pending: [AVAssetResourceLoadingRequest] = []
    private final class Window {
        let start: Int64
        let limit: Int64
        var bytes = Data()
        var task: URLSessionDataTask?
        var retries = 0
        var retrying = false
        var demanded = false
        var consumed: Int64 = 0
        var next: Int64 { start + Int64(bytes.count) }
        init(start: Int64, limit: Int64) {
            self.start = start
            self.limit = limit
            bytes.reserveCapacity(Int(limit - start))
        }
    }
    private var remaining: Int64?
    private var requestsLeft = 40
    var lastFailure: String? { queue.sync { failure } }

    init(url: URL, fileName: String, token: String, fingerprint: String, coverOnly: Bool = false, readAhead: Bool = false) throws {
        guard url.scheme == "https", url.host != nil, url.user == nil, url.password == nil,
              !token.isEmpty else { throw MediaFailure("无效的 HTTPS 播放地址或配对信息") }
        remaining = coverOnly ? 8 * 1024 * 1024 : nil
        prefetchEnabled = readAhead && !coverOnly
        let ext = (fileName as NSString).pathExtension.lowercased()
        layoutUndecided = readAhead && !coverOnly && ext == "mp4"
        // 每次重试使用独立的虚拟资源，避免复用上一次已取消的读取。
        let local = URL(string: "lanmedia://preview/")!.appendingPathComponent(UUID().uuidString).appendingPathExtension(ext)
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
        if !coverOnly { config.networkServiceType = .video }
        if prefetchEnabled { config.httpMaximumConnectionsPerHost = 3 }
        config.timeoutIntervalForRequest = coverOnly ? 4 : 8
        if coverOnly { config.timeoutIntervalForResource = 12 }
        let callbacks = OperationQueue()
        callbacks.maxConcurrentOperationCount = 1
        callbacks.qualityOfService = coverOnly ? .utility : .userInitiated
        callbacks.underlyingQueue = queue
        session = URLSession(configuration: config, delegate: self, delegateQueue: callbacks)
        if prefetchEnabled { watchMemory() }
        asset.resourceLoader.setDelegate(self, queue: queue)
    }

    func stop() {
        asset.cancelLoading()
        asset.resourceLoader.setDelegate(nil, queue: nil)
        queue.async {
            // 取消网络任务前，向 AVFoundation 结束仍由本读取器持有的请求。
            let unfinished = self.pending + self.reads.values.map(\.loading) + self.waiting + [self.detecting].compactMap { $0 }
            for loading in unfinished where !loading.isCancelled && !loading.isFinished {
                loading.finishLoading(with: URLError(.cancelled))
            }
            self.reads.removeAll()
            self.waiting.removeAll()
            self.detecting = nil
            self.layout = nil
            self.pending.removeAll()
            self.nextTurn.removeAll()
            self.scratchAllowed = false
            self.scratch = nil
            self.memoryPressure?.cancel()
            self.memoryPressure = nil
            self.windows.removeAll()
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
        if detecting != nil {
            waiting.append(loading)
            return true
        }
        let start: Int64
        var end: Int64?
        if loading.contentInformationRequest != nil {
            // 探测只需总长度、媒体类型和分段能力，不把前两个字节当成播放数据。
            start = 0
            end = 1
            if layoutUndecided { detecting = loading }
        } else if let data = loading.dataRequest {
            // 一旦开始按原偏移交付，本次会话不能中途更换布局。
            layoutUndecided = false
            start = max(data.currentOffset, data.requestedOffset)
            let (limit, overflow) = data.requestedOffset.addingReportingOverflow(Int64(data.requestedLength))
            guard start >= 0, data.requestsAllDataToEndOfResource || (!overflow && limit > start) else {
                return false
            }
            if let length, start >= (layout?.length ?? length) {
                loading.finishLoading()
                return true
            }
            end = data.requestsAllDataToEndOfResource ? nil : limit - 1
        } else { return false }

        if remaining == nil, let length, etag != nil,
           loading.contentInformationRequest == nil, loading.dataRequest != nil {
            pending.append(loading)
            pump(length)
            return true
        }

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
        startRead(Read(loading, start: start, end: end), session)
        return true
    }

    private func startRead(_ read: Read, _ session: URLSession) {
        var part = request
        part.setValue("bytes=\(read.start)-\(read.end.map(String.init) ?? "")", forHTTPHeaderField: "Range")
        if let etag { part.setValue(etag, forHTTPHeaderField: "If-Range") }
        let task = session.dataTask(with: part)
        // 正片优先于列表封面；不增加首帧等待或改变 AVPlayer 的倍速策略。
        task.priority = remaining == nil ? URLSessionTask.highPriority : URLSessionTask.lowPriority
        reads[task] = read
        task.resume()
    }

    func resourceLoader(_ resourceLoader: AVAssetResourceLoader, didCancel loading: AVAssetResourceLoadingRequest) {
        nextTurn.removeValue(forKey: ObjectIdentifier(loading))
        pending.removeAll { $0 === loading }
        waiting.removeAll { $0 === loading }
        defer { endDetection(loading) }
        if let length { pump(length) }
        guard let task = reads.first(where: { $0.value.loading === loading })?.key else { return }
        reads.removeValue(forKey: task)
        task.cancel()
    }

    private var plan = MediaReadPlan()
    private let scratchQueue = DispatchQueue(label: "com.bcsdl.lanfileserver.range-cache", qos: .userInitiated)
    private var scratch: MediaScratch?
    private var scratchAllowed = false
    private var writesPending = 0
    private var memoryPressure: DispatchSourceMemoryPressure?
    private var prefetchEnabled = false
    private var pumpQueued = false
    private var replayQueued = false

    /// 拖动后仅放弃无请求依赖的推测读取。已收完整块、版本校验和仍在交付的两轨都保留。
    func resetReadHeads() {
        queue.async { [weak self] in
            guard let self, self.prefetchEnabled, let total = self.length else { return }
            self.plan.resetHeads()
            let keep = self.demandedWindows()
            self.windows.removeAll { window in
                guard !window.demanded, window.next < window.limit,
                      !keep.contains(ObjectIdentifier(window)) else { return false }
                window.task?.cancel()
                return true
            }
            self.pump(total)
        }
    }

    // 命中大块预读时给 AVFoundation 留出取消旧读取、提交跳转的机会。
    private func continueReading(_ total: Int64) {
        guard !pumpQueued else { return }
        pumpQueued = true
        queue.async { [weak self] in
            guard let self else { return }
            self.pumpQueued = false
            if !self.pending.isEmpty { self.pump(total) }
        }
    }

    private func continueReplay(_ total: Int64) {
        guard !replayQueued else { return }
        replayQueued = true
        queue.asyncAfter(deadline: .now() + .milliseconds(1)) { [weak self] in
            guard let self else { return }
            self.replayQueued = false
            if !self.pending.isEmpty { self.pump(total) }
        }
    }

    // 仅提前读失败时退回按需拉取，不要让尚未播放到的网络波动打断当前帧。
    private func dropUnusedPrefetch(_ window: Window) -> Bool {
        guard prefetchEnabled, !pending.contains(where: { loading in
            guard let data = loading.dataRequest else { return false }
            guard let offset = sourceOffset(max(data.currentOffset, data.requestedOffset)) else { return false }
            return window.start <= offset && offset < window.limit
        }) else { return false }
        prefetchEnabled = false
        windows.removeAll { $0 === window }
        return true
    }

    private func watchMemory() {
        let monitor = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: queue)
        monitor.setEventHandler { [weak self] in
            guard let self else { return }
            self.plan.reduceMemory()
            self.trim(to: self.plan.slots, keeping: self.demandedWindows(), speculative: false)
        }
        memoryPressure = monitor
        monitor.resume()
    }

    private func sourceOffset(_ cursor: Int64) -> Int64? {
        guard let layout else { return cursor }
        guard cursor < layout.length, case let .source(offset, _) = layout.slice(at: cursor, limit: 1) else {
            return nil
        }
        return offset
    }

    // 先保护所有仍在消费的请求，再处理本轮最新请求，避免两个读头互相取消网络任务。
    private func demandedWindows() -> Set<ObjectIdentifier> {
        var ids = Set<ObjectIdentifier>()
        for loading in pending {
            guard let data = loading.dataRequest else { continue }
            guard let cursor = sourceOffset(max(data.currentOffset, data.requestedOffset)) else { continue }
            if let hit = windows.first(where: { $0.start <= cursor && cursor < $0.limit }) {
                ids.insert(ObjectIdentifier(hit))
            }
        }
        return ids
    }

    private var usedSlots: Int {
        windows.count + (windows.contains { $0.limit - $0.start > MediaReadPlan.block } ? 1 : 0)
    }

    @discardableResult
    private func trim(to slots: Int, keeping: Set<ObjectIdentifier>, speculative: Bool) -> Bool {
        while usedSlots > slots {
            let free = windows.indices.filter { !keeping.contains(ObjectIdentifier(windows[$0])) }
            let cold = free.filter { !plan.protects(windows[$0].start) }
            let complete: (Int) -> Bool = { self.windows[$0].next == self.windows[$0].limit }
            let preferred = cold.first(where: complete)
            // 推测性请求不能替换在途数据、当前读头或其回读区。
            let victim = preferred ?? (speculative ? nil : (free.first(where: complete) ?? cold.first ?? free.first))
            guard let index = victim else { return false }
            let evicted = windows.remove(at: index)
            spill(evicted)
            evicted.task?.cancel()
        }
        return true
    }

    private func window(at offset: Int64, total: Int64, keeping: Set<ObjectIdentifier>,
                        prefetch: Bool = false) -> Window? {
        if let index = windows.firstIndex(where: { $0.start <= offset && offset < $0.limit }) {
            // 还在路上的字节也属于这个窗口，不能因为播放器请求了稍后的位置而重发。
            if prefetch { return windows[index] }
            let window = windows.remove(at: index)
            if !window.demanded { window.task?.priority = URLSessionTask.highPriority }
            window.demanded = true
            plan.visit(window.start)
            windows.append(window)
            return window
        }
        let block = MediaReadPlan.block
        let aligned = offset - offset % block
        if prefetch && receivedRanges.contains(offset) { return nil }
        if !prefetch { plan.visit(aligned, refetch: receivedRanges.contains(offset)) }
        let start = prefetchEnabled ? aligned : offset
        let slots = prefetchEnabled ? plan.slots : 3
        let first = prefetchEnabled && start == 0 && !receivedRanges.contains(0)
        guard trim(to: slots - (first ? 2 : 1), keeping: keeping, speculative: prefetch) else { return nil }
        let nextStart = windows.map(\.start).filter { $0 > offset }.min() ?? total
        let prior = windows.lazy.filter { $0.limit <= offset }.map(\.limit).max() ?? 0
        let base = max(start, prior)
        let size = first ? 2 * block : block
        let window = Window(start: base, limit: base + min(nextStart - base, size))
        window.demanded = !prefetch
        windows.append(window)
        if !prefetch, receivedRanges.contains(offset), let scratch, window.limit - base == block {
            restore(window, from: scratch, total: total)
        } else {
            fetch(window)
        }
        return window
    }

    // 普通顺序播放不落盘。只保留回读后淘汰的完整数据；写队列繁忙时放弃本次缓存。
    private func spill(_ window: Window) {
        guard scratchAllowed, plan.revisiting, writesPending < 2,
              window.demanded, window.next == window.limit else { return }
        if scratch == nil { scratch = MediaScratch() }
        guard let scratch else { return }
        writesPending += 1
        let bytes = window.bytes, start = window.start
        scratchQueue.async { [weak self, weak scratch] in
            scratch?.save(bytes, at: start)
            self?.queue.async { [weak self] in self?.writesPending -= 1 }
        }
    }

    private func restore(_ window: Window, from cache: MediaScratch, total: Int64) {
        let start = window.start
        scratchQueue.async { [weak self, weak cache, weak window] in
            let bytes = cache?.take(start)
            self?.queue.async { [weak self, weak cache, weak window] in
                guard let self, let window, self.windows.contains(where: { $0 === window }) else { return }
                guard let cache, cache === self.scratch, let bytes else {
                    self.fetch(window)
                    return
                }
                window.bytes = bytes
                self.pump(total)
            }
        }
    }

    private func pump(_ total: Int64) {
        pending.removeAll { $0.isCancelled || $0.isFinished }
        if !nextTurn.isEmpty {
            nextTurn = nextTurn.filter { key, _ in pending.contains { ObjectIdentifier($0) == key } }
        }
        var needed = demandedWindows()
        var advanced = false
        var deferred = false
        for loading in pending.reversed() {
            guard let data = loading.dataRequest else { continue }
            let logicalLength = layout?.length ?? total
            let end = data.requestsAllDataToEndOfResource ? logicalLength :
                min(logicalLength, data.requestedOffset + Int64(data.requestedLength))
            var cursor = max(data.currentOffset, data.requestedOffset)
            let key = ObjectIdentifier(loading)
            if let deadline = nextTurn[key], ProcessInfo.processInfo.systemUptime < deadline {
                continueReplay(total)
                continue
            }
            // 仅给重复的开放尾读取留出取消窗口，不延迟首次和指定长度的请求。
            let initial = cursor
            let repeatOffset = deliveredRanges.contains(cursor)
            let pace = MediaReadPlan.paceReplay(openEnded: data.requestsAllDataToEndOfResource,
                                               repeated: repeatOffset, advanced: cursor - data.requestedOffset,
                                               remaining: end - cursor)
            var budget: Int64 = pace ? 64 * 1024 : 192 * 1024
            while cursor < end {
                if budget == 0 || loading.isCancelled || loading.isFinished { break }
                let limit = min(budget, end - cursor)
                let part = layout?.slice(at: cursor, limit: limit) ?? .source(cursor, limit)
                if case let .metadata(bytes) = part {
                    data.respond(with: bytes)
                    let count = Int64(bytes.count)
                    delivered &+= count
                    budget -= count
                    cursor += count
                    continue
                }
                guard case let .source(physical, available) = part,
                      let hit = window(at: physical, total: total, keeping: needed) else {
                    deferred = true
                    break
                }
                if physical >= hit.next {
                    needed.insert(ObjectIdentifier(hit))
                    break
                }
                let count = min(available, hit.next - physical)
                budget -= count
                let offset = Int(physical - hit.start)
                let indices = offset..<(offset + Int(count))
                // 已完整接收的块不再追加数据，可以直接交付切片。
                if hit.next == hit.limit {
                    data.respond(with: hit.bytes[indices])
                } else {
                    data.respond(with: hit.bytes.subdata(in: indices))
                }
                deliveredRanges.add(cursor, count)
                if !repeatOffset { hit.consumed += count }
                delivered &+= count
                cursor += count
            }
            if cursor > initial { advanced = true }
            if cursor == end {
                nextTurn.removeValue(forKey: key)
                if !loading.isCancelled && !loading.isFinished { loading.finishLoading() }
            } else if cursor > initial && !loading.isCancelled && !loading.isFinished {
                if pace {
                    nextTurn[key] = ProcessInfo.processInfo.systemUptime + 0.0009
                    continueReplay(total)
                } else if budget == 0 {
                    continueReading(total)
                }
            }
        }
        pending.removeAll { $0.isCancelled || $0.isFinished }
        // 同一轮内已读完的窗口仍在 needed 内。仅在有交付进展时再调度，避免空转等待。
        if advanced && deferred { continueReading(total) }
        guard prefetchEnabled else { return }

        // 两个独立前沿各预读一块。不能把同一轨上隔一块的两次回读当成两条轨。
        let active = plan.heads.compactMap { head in
            windows.first { $0.start == head && $0.demanded && $0.consumed >= 256 * 1024 && $0.limit < total }
        }
        for hit in active { needed.insert(ObjectIdentifier(hit)) }
        let starts = active.map(\.limit)
        for hit in windows where starts.contains(hit.start) { needed.insert(ObjectIdentifier(hit)) }
        for next in starts {
            if let ahead = window(at: next, total: total, keeping: needed, prefetch: true) {
                needed.insert(ObjectIdentifier(ahead))
            }
        }
    }

    private func fetch(_ window: Window) {
        guard let session, let etag, windows.contains(where: { $0 === window }) else { return }
        var part = request
        part.setValue("bytes=\(window.next)-\(window.limit - 1)", forHTTPHeaderField: "Range")
        part.setValue(etag, forHTTPHeaderField: "If-Range")
        let task = session.dataTask(with: part)
        task.priority = window.demanded ? URLSessionTask.highPriority : URLSessionTask.defaultPriority
        window.retrying = false
        window.task = task
        task.resume()
    }

    private func retry(_ window: Window, after delay: Double) -> Bool {
        guard window.retries < 2, delay <= 3, delay >= 0.1 else { return false }
        window.retries += 1
        window.task = nil
        window.retrying = true
        queue.asyncAfter(deadline: .now() + delay) { [weak self, weak window] in
            guard let self, let window else { return }
            self.fetch(window)
        }
        return true
    }

    private func abortWindows(_ error: Error) {
        scratch = nil
        scratchAllowed = false
        failure = MediaFailure.describe(error)
        for window in windows { window.task?.cancel() }
        windows.removeAll()
        let requests = pending
        pending.removeAll()
        for loading in requests where !loading.isCancelled && !loading.isFinished {
            loading.finishLoading(with: error)
        }
    }

    private func validate(_ response: HTTPURLResponse, start: Int64, end: Int64?) throws -> (Int64, Int64) {
        switch response.statusCode {
        case 206: break
        case 401: throw MediaFailure("配对已失效，请重新配对")
        case 403: throw MediaFailure("没有此文件的读取权限")
        case 400, 404, 416: throw MediaFailure("文件或共享路径已变化，请刷新目录")
        case 429:
            let frequency = response.value(forHTTPHeaderField: "X-LFS-Limit") == "frequency"
            throw MediaFailure(frequency ? "分段读取过于频繁，请稍后重试" : "当前传输任务较多，请稍后重试")
        case 200: throw MediaFailure("文件已变化或服务器未按分段响应，请刷新目录")
        default: throw MediaFailure("媒体读取失败（HTTP \(response.statusCode)）")
        }
        let parts = response.value(forHTTPHeaderField: "Content-Range")?.split(separator: "/")
        let tag = response.value(forHTTPHeaderField: "ETag")
        guard let parts, parts.count == 2, let total = Int64(parts[1]), total > start,
              length == nil || total == length, etag == nil || tag == etag else {
            throw MediaFailure("文件长度或版本已变化，请刷新目录")
        }
        let last = min(end ?? (total - 1), total - 1)
        guard parts[0] == "bytes \(start)-\(last)" else {
            throw MediaFailure("服务器返回了不匹配的媒体范围")
        }
        // 缺少声明、权限变化或不支持版本校验时，不得从磁盘继续拼接本会话。
        scratchAllowed = MediaScratch.permits(response, eligible: length == nil ? prefetchEnabled : scratchAllowed)
        if !scratchAllowed { scratch = nil }
        length = total
        etag = tag
        return (total, last - start + 1)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let http = response as? HTTPURLResponse else { return completionHandler(.cancel) }
        guard reads[dataTask] != nil || windows.contains(where: { $0.task === dataTask }) else {
            return completionHandler(.cancel)
        }
        if let window = windows.first(where: { $0.task === dataTask }) {
            if http.statusCode == 429, dropUnusedPrefetch(window) {
                completionHandler(.cancel)
                return
            }
            if http.statusCode == 429, retry(window, after: Double(http.value(forHTTPHeaderField: "Retry-After") ?? "1") ?? 1) {
                completionHandler(.cancel)
                return
            }
            do {
                _ = try validate(http, start: window.next, end: window.limit - 1)
                completionHandler(.allow)
            } catch {
                completionHandler(.cancel)
                abortWindows(error)
            }
            return
        }
        guard let read = reads[dataTask] else {
            completionHandler(.cancel)
            return
        }
        if http.statusCode == 429, remaining == nil, read.retries < 2,
           let wait = Double(http.value(forHTTPHeaderField: "Retry-After") ?? "1"), (0.1...3).contains(wait) {
            reads.removeValue(forKey: dataTask)
            completionHandler(.cancel)
            read.retries += 1
            queue.asyncAfter(deadline: .now() + wait) { [weak self] in
                guard let self, let session = self.session, !read.loading.isCancelled,
                      !read.loading.isFinished else { return }
                self.startRead(read, session)
            }
            return
        }
        do {
            let (_, expected) = try validate(http, start: read.start, end: read.end)
            read.expected = expected
            completionHandler(.allow)
        } catch {
            finish(dataTask, error: error)
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        if let window = windows.first(where: { $0.task === dataTask }), let length {
            guard data.count <= window.limit - window.next else {
                return abortWindows(MediaFailure("媒体数据超出请求范围"))
            }
            receivedRanges.add(window.next, Int64(data.count))
            window.bytes.append(data)
            pump(length)
            return
        }
        guard let read = reads[dataTask], !read.loading.isCancelled else { return }
        guard data.count <= read.expected - read.received else {
            finish(dataTask, error: MediaFailure("媒体数据超出请求范围"))
            dataTask.cancel()
            return
        }
        read.received += Int64(data.count)
        if read.probe != nil {
            read.probe?.append(data)
            return
        }
        delivered &+= Int64(data.count)
        if read.loading.contentInformationRequest == nil { read.loading.dataRequest?.respond(with: data) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let window = windows.first(where: { $0.task === task }) {
            window.task = nil
            if window.next < window.limit {
                if dropUnusedPrefetch(window) { return }
                let cause = error ?? URLError(.networkConnectionLost)
                if let network = cause as? URLError,
                   [.networkConnectionLost, .timedOut, .cannotConnectToHost].contains(network.code),
                   retry(window, after: 0.15) { return }
                abortWindows(cause)
            } else if let length { pump(length) }
            return
        }
        finish(task, error: error)
    }

    // 首次响应确认版本后再探测。AVFoundation 的并发请求必须看到同一份长度和索引。
    private func probeLayout(_ read: Read, total: Int64) -> Bool {
        guard detecting === read.loading, let session, let etag, !etag.isEmpty,
              !etag.hasPrefix("W/"), total > 4_294_967_295 else { return false }
        let next: Read
        if let bytes = read.probe {
            if let header = read.header {
                layout = try? InterleavedMP4(header: header, moov: bytes)
                return false
            }
            guard let header = InterleavedMP4.Header(bytes, length: total) else { return false }
            next = Read(read.loading, start: header.indexStart, end: total - 1)
            next.header = header
        } else {
            next = Read(read.loading, start: 0, end: 63)
        }
        next.probe = Data()
        startRead(next, session)
        return true
    }

    private func endDetection(_ loading: AVAssetResourceLoadingRequest) {
        guard detecting === loading else { return }
        detecting = nil
        layoutUndecided = false
        let delayed = waiting
        waiting.removeAll()
        for item in delayed where !item.isCancelled && !item.isFinished {
            if !resourceLoader(asset.resourceLoader, shouldWaitForLoadingOfRequestedResource: item) {
                item.finishLoading(with: URLError(.badURL))
            }
        }
    }

    private func finish(_ task: URLSessionTask, error: Error?) {
        guard let read = reads.removeValue(forKey: task) else { return }
        guard !read.loading.isCancelled else { return endDetection(read.loading) }
        if let error = error ?? (read.received != read.expected ? URLError(.networkConnectionLost) : nil) {
            failure = MediaFailure.describe(error)
            read.loading.finishLoading(with: error)
        } else {
            if let info = read.loading.contentInformationRequest, let total = length {
                if probeLayout(read, total: total) { return }
                info.contentType = contentType
                info.contentLength = layout?.length ?? total
                info.isByteRangeAccessSupported = true
            }
            read.loading.finishLoading()
        }
        endDetection(read.loading)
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
