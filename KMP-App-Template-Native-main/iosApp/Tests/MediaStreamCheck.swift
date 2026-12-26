import AVFoundation
import AudioToolbox
import Foundation
import ImageIO
import CoreVideo

/// 仅用于 Mac 回归。检查合成音轨每一秒是否有音频帧、是否有测试音，不以播放时钟代替声音。
private enum ToneCheckState {
    static let lock = NSLock()
    static var running = false
    static var received = [Bool](repeating: false, count: 76)
    static var audible = received
    static var errors = 0
}

enum ToneCheck {
    private typealias State = ToneCheckState

    static func start() {
        State.lock.lock()
        State.running = true
        State.lock.unlock()
    }

    static func record(_ buffers: UnsafeMutablePointer<AudioBufferList>, frames: CMItemCount,
                       range: CMTimeRange, status: OSStatus) {
        guard State.lock.try() else { return }
        defer { State.lock.unlock() }
        guard State.running else { return }
        guard status == noErr else { State.errors += 1; return }
        let time = range.start.seconds
        guard frames > 0, time >= 0, time < 76 else { return }
        let second = Int(time)
        State.received[second] = true
        for buffer in UnsafeMutableAudioBufferListPointer(buffers) {
            guard let base = buffer.mData else { continue }
            let samples = base.assumingMemoryBound(to: Float.self)
            let n = min(Int(buffer.mDataByteSize) / 4, Int(frames) * Int(buffer.mNumberChannels))
            for index in 0..<n where abs(samples[index]) > 0.001 {
                State.audible[second] = true
                return
            }
        }
    }

    static func finish() throws {
        State.lock.lock()
        defer { State.lock.unlock() }
        State.running = false
        // AAC 和变速处理有边界延迟，静音进出各留一秒容差。
        let missing = (1..<76).filter { !State.received[$0] || (!(11...16).contains($0) && !State.audible[$0]) }
        guard missing.isEmpty, !State.audible[13], !State.audible[14], State.errors == 0 else {
            throw MediaFailure("2x tone: missing \(missing), source errors \(State.errors), silence \(State.audible[13...14])")
        }
    }
}

/// 直接编译 App 的读取器，在 Mac 的 AVFoundation 上解码测试片，不使用客户文件。
@main
struct MediaStreamCheck {
    static func log(_ line: String) {
        FileHandle.standardError.write(Data((line + "\n").utf8))
    }

    static func checkSessionCache() {
        let url = URL(string: "https://127.0.0.1/stream")!
        func permits(_ status: Int, _ value: String?, eligible: Bool = true, tag: String? = "\"a\"") -> Bool {
            var headers = value.map { ["X-LFS-Session-Cache": $0] } ?? [:]
            headers["ETag"] = tag
            return MediaScratch.permits(HTTPURLResponse(url: url, statusCode: status,
                                                       httpVersion: nil, headerFields: headers)!, eligible: eligible)
        }
        precondition(!permits(206, nil) && !permits(206, "deny") && !permits(403, "allow"))
        precondition(permits(206, "allow"))
        precondition(!permits(206, "allow", eligible: permits(206, nil)))
        precondition(!permits(206, "allow", tag: nil) && !permits(206, "allow", tag: "W/\"a\""))
        let cache = MediaScratch()
        let block = MediaReadPlan.block
        precondition(Int64(MediaScratch.capacity) * block == 256 * 1024 * 1024)
        cache.save(Data([1, 2]), at: 0)
        precondition(cache.take(0) == nil)
        cache.save(Data(repeating: 0, count: Int(block)) + Data(repeating: 1, count: Int(block)), at: 0)
        for i in 2..<MediaScratch.capacity {
            cache.save(Data(repeating: UInt8(i), count: Int(block)), at: Int64(i) * block)
        }
        precondition(cache.take(0)?.last == 0)
        let last = block * 720
        cache.save(Data(repeating: 111, count: Int(block)), at: last)
        precondition(cache.take(block) == nil && cache.take(0)?.first == 0)
        precondition(cache.take(last)?.last == 111 && cache.take(2 * block)?.first == 2)
        precondition(MediaScratch().take(last) == nil)
        log("SESSION CACHE / CAP / PERMISSIONS PASS")
    }

    static func checkClock() {
        var idle = PlaybackProgress()
        precondition(idle.sample(now: 0, time: 76, active: true, ahead: 0, idle: true) == .none)
        precondition(idle.sample(now: 0.5, time: 76, active: true, ahead: 0, idle: true) == .none)
        precondition(idle.sample(now: 1.25, time: 76, active: true, ahead: 0, idle: true) == .reposition)
        precondition(idle.sample(now: 1.5, time: 76, active: true, ahead: 1, idle: true) == .none)
        precondition(idle.sample(now: 2, time: 76.5, active: true, ahead: 1, idle: true) == .none)
        var clock = PlaybackProgress()
        precondition(clock.sample(now: 0, time: 1322, active: true, ahead: 3) == .none)
        precondition(clock.sample(now: 1.5, time: 1322, active: true, ahead: 0) == .none)
        precondition(clock.sample(now: 2, time: 1322, active: true, ahead: 3) == .resume)
        precondition(clock.sample(now: 3, time: 1322, active: true, ahead: 3) == .none)
        precondition(clock.sample(now: 5, time: 1322, active: true, ahead: 3) == .reposition)
        precondition(clock.sample(now: 9, time: 1322, active: true, ahead: 3) == .none)
        precondition(clock.sample(now: 20, time: 1322, active: true, ahead: 3) == .fail)
        precondition(clock.sample(now: 21, time: 1322, active: false, ahead: 3) == .none)
        precondition(clock.sample(now: 80, time: 1322, active: false, ahead: 3) == .none)
        for sec in 0...25 {
            precondition(clock.sample(now: Double(81 + sec), time: 1322 + Double(sec)/2, active: true, ahead: 4) == .none)
        }
        precondition(clock.sample(now: 114, time: 1320, active: true, ahead: 3) == .none)
        log("CLOCK FREEZE / PAUSE / SEEK / BOUNDED RECOVERY PASS")
    }

    static func checkVirtualFile() throws {
        guard let path = ProcessInfo.processInfo.environment["MEDIA_CHECK_DIR"] else { return }
        let dir = URL(fileURLWithPath: path)
        func load(_ name: String) throws -> Data {
            try Data(contentsOf: dir.appendingPathComponent(name))
        }
        let bytes = try load("header"), moov = try load("moov")
        let tracks = [try load("audio"), try load("video")]
        let sourceStarts: [Int64] = [Int64(bytes.count), 5_651_129_711 + Int64(bytes.count)]
        guard let total = Int64(String(decoding: try load("length"), as: UTF8.self)),
              let h = InterleavedMP4.Header(bytes, length: total) else { throw MediaFailure("Missing header") }
        let layout = try InterleavedMP4(header: h, moov: moov)
        var result = Data()
        var consumed = [0, 0]
        while result.count < layout.length {
            switch layout.slice(at: Int64(result.count), limit: 4093) {
            case .metadata(let part): result.append(part)
            case .source(let pos, let count):
                let i = pos < sourceStarts[1] ? 0 : 1
                let start = Int(pos - sourceStarts[i])
                precondition(start == consumed[i] && count > 0)
                result.append(tracks[i][start..<start+Int(count)])
                consumed[i] += Int(count)
            }
        }
        precondition(consumed == tracks.map(\.count))
        try result.write(to: dir.appendingPathComponent("interleaved.mp4"))
        for (name, distance) in [("stsc", 12), ("co64", 12), ("stts", 12), ("stsz", 8)] {
            var invalid = moov
            guard let pos = invalid.range(of: Data(name.utf8))?.lowerBound else { throw MediaFailure(name) }
            invalid[pos + distance] = 255
            precondition((try? InterleavedMP4(header: h, moov: invalid)) == nil)
        }
        precondition((try? InterleavedMP4(header: h, moov: Data(moov.dropLast()))) == nil)
        log("INTERLEAVED INDEX AND SOURCE BYTES PASS")
    }

    @MainActor
    static func checkTone(_ url: String, pin: String) async throws {
        precondition(PlaybackAudio.supports(format: kAudioFormatMPEG4AAC, channels: 2))
        precondition(!PlaybackAudio.supports(format: kAudioFormatMPEG4AAC, channels: 6))
        precondition(!PlaybackAudio.supports(format: kAudioFormatLinearPCM, channels: 2))
        let session = VideoPlayback()
        defer { session.stop() }
        var issue: String?
        session.onFailure = { issue = $0 }
        ToneCheck.start()
        session.start(url: url + "tone", fileName: "sample.mp4", token: "sample-only", fingerprint: pin)
        var started = false
        for _ in 0..<1150 {
            try await Task.sleep(nanoseconds: 50_000_000)
            if let issue { throw MediaFailure(issue) }
            let time = session.player.currentTime().seconds
            if !started && time > 0.1 {
                precondition(session.player.currentItem?.audioMix != nil)
                started = true
                session.player.rate = 2
            }
            if started && time >= 75.95 {
                try ToneCheck.finish()
                log("AAC 2X TONE / SILENCE / BLACK / 76S PASS")
                return
            }
        }
        throw MediaFailure("2x tone video did not finish")
    }

    @MainActor
    static func checkBlack(_ url: String, pin: String) async throws {
        let session = VideoPlayback()
        var issue: String?
        session.onFailure = { issue = $0 }
        session.start(url: url + "black", fileName: "black.mp4", token: "sample-only", fingerprint: pin)
        defer { session.stop() }
        let player = session.player
        for _ in 0..<200 {
            if issue != nil || player.currentTime().seconds > 0 { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        guard issue == nil, player.currentTime().seconds > 0 else {
            throw MediaFailure(issue ?? "Tail index video could not start")
        }
        guard session.usesInterleavedIndex else { throw MediaFailure("Synthetic index was not activated") }
        for rate: Float in [1, 2] {
            player.pause()
            await player.seek(to: CMTime(seconds: 20, preferredTimescale: 600),
                              toleranceBefore: .zero, toleranceAfter: .zero)
            try await Task.sleep(nanoseconds: 2_000_000_000)
            precondition(player.rate == 0 && abs(player.currentTime().seconds - 20) < 0.1)
            player.playImmediately(atRate: rate)
            var last = 20.0, stationary = 0
            for _ in 0..<90 {
                try await Task.sleep(nanoseconds: 250_000_000)
                let now = player.currentTime().seconds
                stationary = now >= 21 && now - last < 0.04 ? stationary + 1 : 0
                guard stationary < 3 else { throw MediaFailure("Black interval stalled at \(now)") }
                last = now
                if issue != nil || now >= 35 { break }
            }
            guard issue == nil, player.rate == rate, player.currentTime().seconds >= 35 else {
                throw MediaFailure(issue ?? "Playback stopped inside black interval at \(player.currentTime().seconds)")
            }
            log("BLACK 12.6s / TAIL INDEX / 5.65 GB SEPARATION / SEEK \(rate)x PASS")
        }
    }

    @MainActor
    static func main() async throws {
        try checkVirtualFile()
        DispatchQueue.global().asyncAfter(deadline: .now() + 270) {
            log("Media verification timed out")
            exit(1)
        }
        precondition(VideoPlayback.speeds == [0.5, 1, 1.25, 1.5, 2])
        var spans = MediaByteRanges()
        spans.add(8, 4)
        spans.add(0, 4)
        spans.add(2, 8)
        spans.add(5, 1)
        precondition((0..<12).allSatisfy { spans.contains(Int64($0)) })
        precondition(!spans.contains(12))
        spans.add(16, 4)
        precondition(!spans.contains(14) && spans.contains(16))
        let block = MediaReadPlan.block
        var nearby = MediaReadPlan(memory: 4_100_000_000)
        for i: Int64 in [0, 2, 21, 22, 23, 24, 3, 4, 25] { nearby.visit(i * block) }
        precondition(nearby.heads == [25 * block, 4 * block])
        precondition(nearby.protects(3 * block) && nearby.protects(24 * block))
        nearby.visit(13 * block)
        precondition(Set(nearby.heads) == Set([25 * block, 13 * block]))
        var plan = MediaReadPlan(memory: 4_100_000_000)
        precondition(plan.slots == 8)
        plan.visit(0)
        plan.visit(720 * block)
        precondition(plan.slots == 16)
        for n in 1...22 { plan.visit(Int64(n) * block) }
        plan.visit(block, refetch: true)
        for n in 2...12 { plan.visit(Int64(n) * block) }
        for n in 23...115 {
            plan.visit(Int64(n) * block)
            plan.visit(10 * block)
            plan.visit(Int64(n - 15) * block)
        }
        precondition(plan.slots == 40 && plan.heads.count == 2)
        precondition(plan.protects(10 * block) && plan.protects(115 * block))
        precondition(plan.protects(100 * block) && !plan.protects(60 * block))
        plan.reduceMemory()
        precondition(plan.slots == 8)
        plan.resetHeads()
        precondition(plan.heads.isEmpty && plan.slots == 8)
        let paced = (0..<1024).filter {
            MediaReadPlan.paceReplay(openEnded: true, repeated: true, advanced: Int64($0) * 65536, remaining: 2 * block)
        }
        precondition(paced == [0, 1])
        precondition(!MediaReadPlan.paceReplay(openEnded: false, repeated: true, advanced: 0, remaining: 2 * block))
        precondition(!MediaReadPlan.paceReplay(openEnded: true, repeated: false, advanced: 0, remaining: 2 * block))
        log("DUAL READ FRONTIERS / PRESSURE PASS")
        checkClock()
        checkSessionCache()
        let pin = CommandLine.arguments[1]
        let url = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2."
        func makeStream(_ ext: String, token: String = "sample-only", badPin: Bool = false) throws -> MediaStream {
            try MediaStream(url: URL(string: url + ext)!, fileName: "sample." + ext, token: token,
                            fingerprint: badPin ? String(repeating: "0", count: 64) : pin)
        }
        for ext in ["mp4", "mov", "busy", "short"] {
            let session = VideoPlayback()
            let start = ProcessInfo.processInfo.systemUptime
            var failure: String?
            session.onFailure = { failure = $0 }
            session.start(url: url + ext, fileName: ext == "mov" ? "sample.mov" : "sample.mp4", token: "sample-only", fingerprint: pin)
            let player = session.player
            for _ in 0..<250 {
                if failure != nil || (player.timeControlStatus == .playing && player.currentTime().seconds > 0) { break }
                try await Task.sleep(nanoseconds: 40_000_000)
            }
            guard failure == nil, player.timeControlStatus == .playing, player.currentTime().seconds > 0 else {
                throw MediaFailure(failure ?? "Video did not start")
            }
            let ms = Int((ProcessInfo.processInfo.systemUptime - start) * 1000)
            precondition(player.automaticallyWaitsToMinimizeStalling)
            precondition(player.currentItem?.preferredForwardBufferDuration == 12)
            precondition(player.currentItem?.audioMix == nil)
            if ext == "mp4" {
                for second in [4, 1, 3] {
                    await player.seek(to: CMTime(seconds: Double(second), preferredTimescale: 600),
                                      toleranceBefore: .zero, toleranceAfter: .zero)
                    try await Task.sleep(nanoseconds: 200_000_000)
                    precondition(player.currentTime().seconds >= Double(second) && failure == nil)
                }
            }
            player.pause()
            player.defaultRate = 1.5
            player.play()
            precondition(player.rate == 1.5)
            session.stop()
            try await Task.sleep(nanoseconds: 100_000_000)
            precondition(player.rate == 0 && player.currentItem == nil && failure == nil)
            log("VIDEO START / SPEED / CLOSE PASS \(ext), clock advancing within \(ms) ms")
        }
        try await checkBlack(url, pin: pin)
        try await checkTone(url, pin: pin)
        // Force a watchdog failure while the server is holding an unanswered request.
        let stalled = VideoPlayback(watchInterval: 3_000_000_000)
        var timeoutMessage: String?
        stalled.onFailure = { timeoutMessage = $0 }
        stalled.start(url: url + "slow", fileName: "sample.mp4", token: "sample-only", fingerprint: pin)
        for _ in 0..<100 {
            if timeoutMessage != nil { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        guard timeoutMessage?.contains("超时") == true, stalled.player.currentItem == nil else {
            throw MediaFailure("Watchdog failed to close stalled playback")
        }
        log("WATCHDOG CANCEL PASS")
        timeoutMessage = nil
        stalled.start(url: url + "mp4", fileName: "sample.mp4", token: "sample-only", fingerprint: pin)
        for _ in 0..<100 {
            if timeoutMessage != nil || stalled.player.currentTime().seconds > 0.05 { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        guard timeoutMessage == nil, stalled.player.currentTime().seconds > 0.05 else {
            throw MediaFailure(timeoutMessage ?? "Playback failed to recover after timeout")
        }
        stalled.stop()
        log("TIMEOUT AND RETRY PASS")

        // 首段被测试服务暂时挂起；第二段必须重叠请求，并在 2 倍速下跨过多个窗口。
        let pipeline = VideoPlayback()
        var issue: String?
        pipeline.onFailure = { issue = $0 }
        pipeline.start(url: url + "pipeline", fileName: "sample.mp4", token: "sample-only", fingerprint: pin)
        let fast = pipeline.player
        for _ in 0..<200 {
            if issue != nil || fast.currentTime().seconds > 0.05 { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        guard issue == nil, fast.currentTime().seconds > 0 else { throw MediaFailure(issue ?? "Pipeline startup failed") }
        fast.rate = 2
        let from = fast.currentTime().seconds
        let began = ProcessInfo.processInfo.systemUptime
        try await Task.sleep(nanoseconds: 1_800_000_000)
        let playbackElapsed = ProcessInfo.processInfo.systemUptime - began
        let advanced = fast.currentTime().seconds - from
        guard issue == nil, advanced >= min(playbackElapsed * 1.75, 3.4) else {
            throw MediaFailure(issue ?? "Slow 2x timeline: \(advanced) over \(playbackElapsed)s")
        }
        await fast.seek(to: CMTime(seconds: 0.5, preferredTimescale: 600),
                        toleranceBefore: .zero, toleranceAfter: .zero)
        try await Task.sleep(nanoseconds: 400_000_000)
        guard issue == nil, fast.currentTime().seconds > 0.5, fast.rate == 2 else {
            throw MediaFailure(issue ?? "Pipeline seek failed")
        }
        pipeline.stop()
        let probe = URL(string: "https://127.0.0.1:19847/pipeline-result")!
        let verifier = PairedFileSession(url: probe, fingerprint: pin)
        let check = URLSession(configuration: .ephemeral, delegate: verifier, delegateQueue: nil)
        defer { check.invalidateAndCancel() }
        let (_, response) = try await check.data(from: probe)
        guard (response as? HTTPURLResponse)?.statusCode == 204 else {
            throw MediaFailure("No adjacent request while first range was held")
        }
        log("OVERLAPPED RANGE / 2X / SEEK PASS \(advanced) over \(playbackElapsed)s")
        let split = VideoPlayback()
        var splitError: String?
        split.onFailure = { splitError = $0 }
        split.start(url: url + "split", fileName: "sample.mp4", token: "sample-only", fingerprint: pin)
        let tracksPlayer = split.player
        for _ in 0..<200 {
            if splitError != nil || tracksPlayer.currentTime().seconds > 0.05 { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        guard splitError == nil, tracksPlayer.currentTime().seconds > 0 else {
            throw MediaFailure(splitError ?? "Split tracks did not start")
        }
        // 比较同一段媒体。CI 主机调度延迟曾让固定 4 秒的等待多播放近半秒。
        let startSplit = tracksPlayer.currentTime().seconds
        let splitStart = ProcessInfo.processInfo.systemUptime
        tracksPlayer.rate = 2
        while splitError == nil, tracksPlayer.currentTime().seconds - startSplit < 8,
              ProcessInfo.processInfo.systemUptime - splitStart < 4 {
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        let splitElapsed = ProcessInfo.processInfo.systemUptime - splitStart
        let delta = tracksPlayer.currentTime().seconds - startSplit
        split.stop()
        let (payload, _) = try await check.data(from: URL(string: "https://127.0.0.1:19847/split-stats")!)
        let stats = try JSONDecoder().decode([Int].self, from: payload)
        guard stats.count == 3, stats[2] > 0, stats[2] <= stats[1] else {
            throw MediaFailure("Invalid split range statistics")
        }
        let repeated = stats[1] - stats[2]
        log("SPLIT TRACKS 2X: \(stats[0]) requests, \(stats[1]) bytes, repeated \(repeated), advanced \(delta)s in \(splitElapsed)s")
        guard stats[0] <= 32, stats[1] <= 160 * 1024 * 1024, repeated < stats[1] / 4 else {
            throw MediaFailure("Split tracks triggered repeated range downloads")
        }
        guard delta > 6.8, splitError == nil else { throw MediaFailure(splitError ?? "Split playback stalled") }
        // Sustain 2x past the 64s mark with a separate, contiguous AAC track.
        let long = VideoPlayback()
        var longError: String?
        long.onFailure = { longError = $0 }
        long.start(url: url + "apart", fileName: "sample.mp4", token: "sample-only", fingerprint: pin)
        let dual = long.player
        let frames = AVPlayerItemVideoOutput(pixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA
        ])
        guard let longItem = dual.currentItem else { throw MediaFailure("No item for frame sampling") }
        longItem.add(frames)
        for _ in 0..<240 {
            if longError != nil || dual.currentTime().seconds > 0.05 { break }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        guard longError == nil, dual.currentTime().seconds > 0 else {
            throw MediaFailure(longError ?? "Separated AAC did not start")
        }
        precondition(longItem.audioMix == nil)
        dual.rate = 2
        let beganLong = dual.currentTime().seconds
        var prior = beganLong
        var least = 10.0
        var samplesWithVideo = 0
        for sec in 1...72 {
            try await Task.sleep(nanoseconds: 1_000_000_000)
            let stamp = dual.currentTime()
            let t = stamp.seconds
            if frames.hasNewPixelBuffer(forItemTime: stamp),
               let frame = frames.copyPixelBuffer(forItemTime: stamp, itemTimeForDisplay: nil),
               CVPixelBufferGetWidth(frame) == 640, CVPixelBufferGetHeight(frame) == 360 {
                samplesWithVideo += 1
            }
            if sec > 1 {
                least = min(least, t - prior)
                if t - prior < 1.75 {
                    let ranges = longItem.loadedTimeRanges.map { $0.timeRangeValue.end.seconds }
                    log("LONG 2X low advance at \(sec)s: \(t - prior), rate \(dual.rate), status \(dual.timeControlStatus.rawValue), buffered ends \(ranges)")
                }
            }
            prior = t
            if sec % 12 == 0 {
                let ahead = longItem.loadedTimeRanges.map { $0.timeRangeValue.end.seconds - t }.max() ?? 0
                log("LONG 2X \(sec)s: \(t)s, ahead \(ahead)s")
            }
            if longError != nil { break }
        }
        long.stop()
        let (longData, _) = try await check.data(from: URL(string: "https://127.0.0.1:19847/apart-stats")!)
        let totals = try JSONDecoder().decode([Int].self, from: longData)
        log("LONG 2X RESULT: \(totals) minimum advance \(least)s frames \(samplesWithVideo)/72")
        guard longError == nil, least > 0.5, prior - beganLong >= 139, samplesWithVideo >= 68,
              totals.count == 3, totals[2] > 0, totals[2] <= totals[1], totals[1] - totals[2] < totals[1] / 4,
              totals[1] >= 560 * 1024 * 1024, totals[1] < 1100 * 1024 * 1024 else {
            throw MediaFailure(longError ?? "Long separated stream stalled or reread excessively")
        }
        log("LONG SEPARATED 2X PASS")
        let changed = try MediaStream(url: URL(string: url + "changed")!, fileName: "test.mp4",
                                     token: "sample-only", fingerprint: pin)
        defer { changed.stop() }
        do { _ = try await changed.asset.load(.tracks) } catch {}
        guard changed.lastFailure?.contains("版本已变化") == true else {
            throw MediaFailure("Modified stream was not rejected")
        }
        log("REJECT MODIFIED RANGE PASS")
        let cancelled = VideoPlayback()
        cancelled.onFailure = { _ in preconditionFailure("Closed player reported an error") }
        cancelled.start(url: url + "mp4", fileName: "sample.mp4", token: "sample-only", fingerprint: pin)
        cancelled.stop()
        try await Task.sleep(nanoseconds: 250_000_000)
        precondition(cancelled.player.currentItem == nil && cancelled.player.rate == 0)
        log("CLOSE DURING STARTUP PASS")
        // Both AVFoundation slots are occupied. A PNG must still decode, and cancelling
        // one request plus timing out the other must release the slots for MP4 and MOV.
        let slow = URL(string: url + "slow")!
        func blockedCover(_ timeout: Duration) -> Task<CGImage?, Never> {
            Task {
                try? await MediaStream.cover(url: slow, fileName: "slow.mp4",
                    token: "sample-only", fingerprint: pin, video: true, timeout: timeout)
            }
        }
        let cancelledCover = blockedCover(.seconds(10))
        let timedCover = blockedCover(.seconds(2))
        try await Task.sleep(for: .milliseconds(300))
        let png = NSMutableData()
        let destination = CGImageDestinationCreateWithData(png, "public.png" as CFString, 1, nil)!
        let context = CGContext(data: nil, width: 720, height: 360, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        precondition(CGImageDestinationFinalize(destination))
        let imageStart = ProcessInfo.processInfo.systemUptime
        for _ in 0..<7 {
            let cover = try await MediaStream.imageCover(data: png as Data)
            precondition(cover?.width == 192 && cover?.height == 96)
        }
        let elapsed = ProcessInfo.processInfo.systemUptime - imageStart
        guard elapsed < 1.5 else { throw MediaFailure("Images blocked behind video covers") }
        log("SEVEN PNG WHILE VIDEO BLOCKED PASS")
        cancelledCover.cancel()
        let first = await cancelledCover.value
        log("THUMB CANCEL RETURNED")
        let second = await timedCover.value
        guard first == nil, second == nil, ProcessInfo.processInfo.systemUptime - imageStart < 3.5 else {
            throw MediaFailure("Cover cancellation or timeout did not complete")
        }
        log("THUMB CANCEL / TIMEOUT / SEVEN PNG PASS")
        for ext in ["mp4", "mov", "cover", "mp3"] {
            let image = try await MediaStream.cover(
                url: URL(string: url + ext)!, fileName: ext == "cover" ? "sample.mp3" : "sample." + ext,
                token: "sample-only", fingerprint: pin, video: ["mp4", "mov"].contains(ext)
            )
            if ext == "mp3" {
                guard image == nil else { throw MediaFailure("Unexpected artwork") }
            } else {
                guard let image, max(image.width, image.height) <= 192 else { throw MediaFailure("Missing or oversized \(ext) artwork") }
            }
            log("THUMB PASS \(ext)")
        }
        for ext in ["mp4", "mov", "m4a", "mp3", "wav", "flac", "aiff", "aac", "3gp", "mkv", "avi", "webm", "opus"] {
            log("DECODE START \(ext)")
            let source = try makeStream(ext)
            defer { source.stop() }
            do {
                let video = ["mp4", "mov", "3gp", "mkv", "avi", "webm"].contains(ext)
                let tracks = try await source.asset.loadTracks(withMediaType: video ? .video : .audio)
                guard let track = tracks.first else { throw MediaFailure("Missing track") }
                if video {
                    let generator = AVAssetImageGenerator(asset: source.asset)
                    generator.requestedTimeToleranceBefore = .zero
                    generator.requestedTimeToleranceAfter = .zero
                    for second in [0, 4, 1] {
                        let frame = try await generator.image(at: CMTime(seconds: Double(second), preferredTimescale: 600))
                        precondition(frame.image.width == 320 && frame.image.height == 180)
                    }
                } else {
                    let reader = try AVAssetReader(asset: source.asset)
                    let output = AVAssetReaderTrackOutput(track: track, outputSettings: [AVFormatIDKey: kAudioFormatLinearPCM])
                    reader.add(output)
                    guard reader.startReading(), let buffer = output.copyNextSampleBuffer(),
                          CMSampleBufferGetNumSamples(buffer) > 0 else {
                        throw reader.error ?? MediaFailure("Audio did not decode")
                    }
                    reader.cancelReading()
                }
                log("DECODE PASS \(ext)")
            } catch {
                log("DECODE UNAVAILABLE \(ext) \(source.lastFailure ?? error.localizedDescription)")
                if ["mp4", "mov", "mp3", "m4a", "wav"].contains(ext) { throw error }
            }
        }
        for (ext, token, mismatch, expected) in [
            ("mp4", "invalid", false, "配对"), ("forbidden", "sample-only", false, "权限"),
            ("redirect", "sample-only", false, "302"), ("mp4", "sample-only", true, "HTTPS")
        ] {
            let source = try makeStream(ext, token: token, badPin: mismatch)
            defer { source.stop() }
            var rejected = false
            do { _ = try await source.asset.load(.tracks) } catch { rejected = true }
            guard rejected, source.lastFailure?.contains(expected) == true else {
                throw MediaFailure("Expected \(expected), got \(source.lastFailure ?? "no loader error")")
            }
            log("REJECT PASS \(expected)")
        }
    }
}
