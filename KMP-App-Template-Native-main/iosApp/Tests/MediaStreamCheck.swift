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
        let pin = CommandLine.arguments[1]
        let url = "https://127.0.0.1:19847/api/stream?rootId=test&path=%2F%E6%A0%B7%E7%89%87%20%231%2B2."
        func makeStream(_ ext: String, token: String = "sample-only", badPin: Bool = false) throws -> MediaStream {
            try MediaStream(url: URL(string: url + ext)!, fileName: "sample." + ext, token: token,
                            fingerprint: badPin ? String(repeating: "0", count: 64) : pin)
        }
        precondition(!CompatibleMedia.validManifest(Data("#EXTM3U\nhttps://invalid.example/item.ts".utf8)))
        for ext in ["mkv", "aiff"] {
            let relay = try CompatibleMedia(url: URL(string: url + ext)!, token: "sample-only", fingerprint: pin)
            defer { relay.stop() }
            let local: URL
            if ext == "mkv" {
                let tracks = try await relay.tracks()
                precondition(tracks.audio.map(\.id) == ["0", "1"] && tracks.subtitles.first?.id == "s0")
                precondition(tracks.subtitleOffsetLimitMs == 30000 && tracks.subtitles.last?.id == "s1")
                local = try await relay.open(height: 0, force: false, audio: 1,
                                             subtitle: "s1", revision: tracks.revision, subtitleOffsetMs: -1200)
            } else {
                local = try await relay.open(height: 0, force: false)
            }
            guard local.host == "127.0.0.1", !local.absoluteString.contains("sample-only") else {
                throw MediaFailure("Unexpected relay URI")
            }
            let (manifest, _) = try await URLSession.shared.data(from: local)
            guard CompatibleMedia.validManifest(manifest) else { throw MediaFailure("Local playlist failed") }
            let (segment, _) = try await URLSession.shared.data(from: local.deletingLastPathComponent().appendingPathComponent("0.ts"))
            guard segment.first == 0x47, segment.count.isMultiple(of: 188) else { throw MediaFailure("Invalid TS data") }
            log("HLS playlist and TS OK \(ext)")
            let asset = AVURLAsset(url: local)
            let item = AVPlayerItem(asset: asset)
            let player = AVPlayer(playerItem: item)
            player.automaticallyWaitsToMinimizeStalling = false
            player.isMuted = true
            defer { player.pause() }
            log("HLS player created \(ext)")
            player.play()
            for _ in 0..<140 {
                try await Task.sleep(nanoseconds: 100_000_000)
                if item.status == .failed { throw item.error ?? MediaFailure("HLS failed") }
                if item.status == .readyToPlay { break }
            }
            log("HLS player \(item.status.rawValue) ranges=\(item.loadedTimeRanges.count) duration=\(item.duration.seconds) \(ext)")
            guard item.status == .readyToPlay else { throw MediaFailure("HLS startup timeout " + ext) }
            player.pause()
            player.seek(to: CMTime(seconds: 3, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero) { _ in }
            for _ in 0..<120 {
                try await Task.sleep(nanoseconds: 100_000_000)
                if player.currentTime().seconds >= 2.9 && !item.loadedTimeRanges.isEmpty { break }
            }
            log("HLS seek time=\(player.currentTime().seconds) ranges=\(item.loadedTimeRanges.count)")
            guard player.currentTime().seconds >= 2.9, !item.loadedTimeRanges.isEmpty else { throw MediaFailure("HLS seek failed") }
            log("HLS PASS \(ext)")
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
