import AVFoundation
import Foundation
import ImageIO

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
        precondition(VideoPlayback.speeds == [0.5, 1, 1.25, 1.5, 2])
        let pin = CommandLine.arguments[1]
        let url = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2."
        func makeStream(_ ext: String, token: String = "sample-only", badPin: Bool = false) throws -> MediaStream {
            try MediaStream(url: URL(string: url + ext)!, fileName: "sample." + ext, token: token,
                            fingerprint: badPin ? String(repeating: "0", count: 64) : pin)
        }
        for ext in ["mp4", "mov"] {
            let session = VideoPlayback()
            let start = ProcessInfo.processInfo.systemUptime
            var failure: String?
            session.onFailure = { failure = $0 }
            session.start(url: url + ext, fileName: "sample." + ext, token: "sample-only", fingerprint: pin)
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
            player.pause()
            player.defaultRate = 1.5
            player.play()
            precondition(player.rate == 1.5)
            session.stop()
            try await Task.sleep(nanoseconds: 100_000_000)
            precondition(player.rate == 0 && player.currentItem == nil && failure == nil)
            log("VIDEO START / SPEED / CLOSE PASS \(ext), clock advancing within \(ms) ms")
        }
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
