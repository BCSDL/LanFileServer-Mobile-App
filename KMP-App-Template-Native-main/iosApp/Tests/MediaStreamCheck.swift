import AVFoundation
import Foundation

/// 直接编译 App 的读取器，在 Mac 的 AVFoundation 上解码测试片，不使用客户文件。
@main
struct MediaStreamCheck {
    static func log(_ line: String) {
        FileHandle.standardError.write(Data((line + "\n").utf8))
    }

    @MainActor
    static func main() async throws {
        DispatchQueue.global().asyncAfter(deadline: .now() + 100) {
            log("Media verification timed out")
            exit(1)
        }
        let running = FullscreenPlayback(status: .playing, rate: 1.5, defaultRate: 1)
        let stopped = FullscreenPlayback(status: .paused, rate: 0, defaultRate: 1.5)
        let loading = FullscreenPlayback(status: .waitingToPlayAtSpecifiedRate, rate: 0, defaultRate: 1.25)
        precondition(running.resumeRate(after: .paused, position: 4, duration: 10) == 1.5)
        precondition(stopped.resumeRate(after: .paused, position: 4, duration: 10) == nil)
        precondition(loading.resumeRate(after: .paused, position: 4, duration: 10) == 1.25)
        precondition(running.resumeRate(after: .playing, position: 4, duration: 10) == nil)
        precondition(running.resumeRate(after: .paused, position: 10, duration: 10) == nil)
        precondition(running.resumeRate(after: .paused, position: .nan, duration: 10) == nil)
        let buffered = [CMTimeRange(start: .zero, duration: CMTime(value: 5, timescale: 1)),
                        CMTimeRange(start: CMTime(value: 8, timescale: 1), duration: CMTime(value: 2, timescale: 1))]
        precondition(running.canContinueImmediately(empty: false, position: 4, ranges: buffered))
        precondition(!running.canContinueImmediately(empty: true, position: 4, ranges: buffered))
        precondition(!running.canContinueImmediately(empty: false, position: 5, ranges: buffered))
        precondition(!running.canContinueImmediately(empty: false, position: 7, ranges: buffered))
        precondition(!running.canContinueImmediately(empty: false, position: 4, ranges: []))
        precondition(!stopped.canContinueImmediately(empty: false, position: 4, ranges: buffered))
        precondition(!loading.canContinueImmediately(empty: false, position: 4, ranges: buffered))
        log("FULLSCREEN PLAYBACK STATE AND BUFFER PASS")
        let pin = CommandLine.arguments[1]
        let url = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2."
        func makeStream(_ ext: String, token: String = "sample-only", badPin: Bool = false) throws -> MediaStream {
            try MediaStream(url: URL(string: url + ext)!, fileName: "sample." + ext, token: token,
                            fingerprint: badPin ? String(repeating: "0", count: 64) : pin)
        }
        do {
            let source = try makeStream("mp4")
            let player = PreviewVideoPlayer(playerItem: AVPlayerItem(asset: source.asset))
            defer {
                player.cancelExit()
                player.pause()
                player.replaceCurrentItem(with: nil)
                source.stop()
            }
            player.defaultRate = 1.5
            @MainActor func playUntilClockAdvances() async throws {
                let start = player.currentTime().seconds
                player.play()
                for _ in 0..<200 {
                    if player.rate == 1.5 && player.timeControlStatus == .playing &&
                        player.currentTime().seconds > (start.isFinite ? start : 0) + 0.05 { return }
                    try await Task.sleep(nanoseconds: 50_000_000)
                }
                throw MediaFailure("Sample clock did not advance at 1.5x")
            }
            try await playUntilClockAdvances()
            let before = player.currentTime().seconds
            let id = player.beginExit { true }
            player.pause()
            precondition(player.rate == 1.5 && player.isCurrentExit(id))
            try await Task.sleep(nanoseconds: 120_000_000)
            precondition(player.currentTime().seconds > before)
            player.pause()
            precondition(player.rate == 0)
            _ = player.beginExit { true }
            player.pause()
            precondition(player.rate == 0 && !player.isCurrentExit(id))
            try await playUntilClockAdvances()
            _ = player.beginExit { true }
            player.rate = 0
            precondition(player.rate == 1.5, "Rate zero stopped the handoff clock")
            player.cancelExit()
            player.pause()
            precondition(player.rate == 0)
            try await playUntilClockAdvances()
            _ = player.beginExit { false }
            player.pause()
            precondition(player.rate == 0)
            log("FULLSCREEN PLAYER CLOCK PASS")
        }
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
