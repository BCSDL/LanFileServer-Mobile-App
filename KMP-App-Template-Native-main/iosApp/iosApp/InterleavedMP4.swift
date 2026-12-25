import Foundation

/// 只改变 AVFoundation 看到的块顺序。网络、版本校验和会话缓存始终使用原文件偏移。
struct InterleavedMP4 {
    struct Header {
        let bytes: Data
        let indexStart: Int64

        // 只接受单个扩展长度 mdat 和有界的尾索引；fast-start、分片等均走原路径。
        init?(_ prefix: Data, length: Int64) {
            guard prefix.count >= 24, prefix.startIndex == 0,
                  prefix[4..<8].elementsEqual("ftyp".utf8) else { return nil }
            let start = Int(prefix.be32(0))
            guard start >= 16, start <= prefix.count - 16,
                  prefix.be32(start) == 1, prefix[start+4..<start+8].elementsEqual("mdat".utf8),
                  let size = Int64(exactly: prefix.be64(start + 8)),
                  size > 16, size < length - Int64(start) else { return nil }
            indexStart = Int64(start) + size
            guard (128...6_291_456).contains(length - indexStart) else { return nil }
            bytes = prefix.prefix(start + 16)
        }
    }

    private struct Span {
        let destination: Int64
        let source: Int64
    }

    enum Slice {
        case metadata(Data)
        case source(Int64, Int64)
    }

    private let prefix: Data
    private let spans: [Span]
    private let index: Data
    private let indexStart: Int64
    var length: Int64 { indexStart + Int64(index.count) }

    func slice(at offset: Int64, limit: Int64) -> Slice {
        precondition(offset >= 0 && offset < length && limit > 0)
        if offset < Int64(prefix.count) {
            return .metadata(prefix[Int(offset)...].prefix(Int(limit)))
        }
        if offset >= indexStart {
            return .metadata(index[Int(offset - indexStart)...].prefix(Int(limit)))
        }
        var lo = 0, hi = spans.count
        while lo + 1 < hi {
            let mid = (lo + hi) / 2
            if spans[mid].destination <= offset { lo = mid } else { hi = mid }
        }
        let end = hi < spans.count ? spans[hi].destination : indexStart
        return .source(spans[lo].source + (offset - spans[lo].destination), min(end - offset, limit))
    }

    private enum Invalid: Error { case unsupported }
    private struct Box {
        let name: String
        let range: Range<Int>
        var start: Int { range.lowerBound }
        var size: Int { range.count }
    }

    private struct Chunk {
        let time: Double
        let source: Int64
        let bytes: Int64
        let samples: Int
    }

    private struct Track {
        let kind: String
        let parents: [Box]
        let stsc: Box
        let co64: Box
        let chunks: [Chunk]
    }

    /// 只处理两条自包含、无加密的 AVC/AAC 轨。遇到未知偏移表或不完整索引不做猜测。
    private struct Parser {
        let data: Data
        let payload: Range<Int64>

        func children(_ parent: Box, allowed: Set<String>) throws -> [Box] {
            var result: [Box] = []
            var p = parent.start + 8
            while p < parent.range.upperBound {
                let left = parent.range.upperBound - p
                guard left >= 8, result.count < 32 else { throw Invalid.unsupported }
                let size = Int(data.be32(p))
                let name = String(decoding: data[p+4..<p+8], as: UTF8.self)
                guard size >= 8, size <= left, allowed.contains(name) else { throw Invalid.unsupported }
                result.append(Box(name: name, range: p..<p+size))
                p += size
            }
            return result
        }

        func one(_ name: String, in boxes: [Box], minSize: Int = 8) throws -> Box {
            let matches = boxes.filter { $0.name == name }
            guard matches.count == 1, let b = matches.first, b.size >= minSize else { throw Invalid.unsupported }
            return b
        }

        func count(_ b: Box, stride: Int, header: Int = 16) throws -> Int {
            guard b.size >= header, data.be32(b.start + 8) == 0 else { throw Invalid.unsupported }
            let n = Int(data.be32(b.start + header - 4))
            guard (1...400_000).contains(n), header + n * stride == b.size else { throw Invalid.unsupported }
            return n
        }

        func track(_ trak: Box, root: Box) throws -> Track {
            let track = try children(trak, allowed: ["tkhd", "edts", "mdia", "udta"])
            let mdia = try one("mdia", in: track)
            let media = try children(mdia, allowed: ["mdhd", "hdlr", "minf"])
            let mdhd = try one("mdhd", in: media, minSize: 32)
            let scale = Int64(data.be32(mdhd.start + 20))
            let h = try one("hdlr", in: media, minSize: 20).start
            let kind = String(decoding: data[h+16..<h+20], as: UTF8.self)
            guard data[mdhd.start + 8] == 0, scale > 0, kind == "vide" || kind == "soun" else {
                throw Invalid.unsupported
            }
            let minf = try one("minf", in: media)
            let info = try children(minf, allowed: ["vmhd", "smhd", "dinf", "stbl"])
            let dinf = try one("dinf", in: info)
            let refs = try children(dinf, allowed: ["dref"])
            let ref = try one("dref", in: refs, minSize: 28).start
            guard data.be32(ref+12) == 1, data.be32(ref+16) == 12,
                  data[ref+20..<ref+24].elementsEqual("url ".utf8), data.be32(ref+24) == 1 else {
                throw Invalid.unsupported
            }
            let stbl = try one("stbl", in: info)
            let tables = try children(stbl, allowed: ["stsd", "stts", "stss", "ctts", "stsc", "stsz",
                                                       "co64", "sgpd", "sbgp"])
            let sd = try one("stsd", in: tables, minSize: 32).start
            let codec = kind == "vide" ? "avc1" : "mp4a"
            guard data.be32(sd+12) == 1, data[sd+20..<sd+24].elementsEqual(codec.utf8),
                  data[sd+30] == 0, data[sd+31] == 1 else { throw Invalid.unsupported }
            let stsc = try one("stsc", in: tables)
            let co64 = try one("co64", in: tables)
            let stts = try one("stts", in: tables)
            let stsz = try one("stsz", in: tables, minSize: 20)
            let offsets = try count(co64, stride: 8)
            let runs = try count(stsc, stride: 12)
            let times = try count(stts, stride: 8)
            let samples = try count(stsz, stride: 4, header: 20)
            guard data.be32(stsz.start+12) == 0, offsets <= 80_000 else { throw Invalid.unsupported }
            var run = 0, perChunk = 0, next = 1, sample = 0, timeRun = 0, left = 0
            var dts: Int64 = 0, delta: Int64 = 0, previousEnd = payload.lowerBound
            var chunks: [Chunk] = []
            for i in 1...offsets {
                if i == next {
                    let p = stsc.start + 16 + run * 12
                    guard run < runs, data.be32(p) == i, data.be32(p+8) == 1 else { throw Invalid.unsupported }
                    perChunk = Int(data.be32(p+4))
                    run += 1
                    next = run < runs ? Int(data.be32(p+12)) : offsets + 1
                    guard next > i, next <= offsets + 1, perChunk > 0 else { throw Invalid.unsupported }
                }
                guard let offset = Int64(exactly: data.be64(co64.start + 16 + 8 * (i - 1))),
                      offset >= previousEnd, offset < payload.upperBound, perChunk <= samples - sample else {
                    throw Invalid.unsupported
                }
                var pos = offset, start = offset, first = sample, tick = dts
                for j in 1...perChunk {
                    if left == 0 {
                        guard timeRun < times else { throw Invalid.unsupported }
                        let p = stts.start + 16 + timeRun * 8
                        left = Int(data.be32(p))
                        delta = Int64(data.be32(p+4))
                        guard left > 0, delta > 0 else { throw Invalid.unsupported }
                        timeRun += 1
                    }
                    let bytes = Int64(data.be32(stsz.start + 20 + sample * 4))
                    guard bytes > 0, bytes <= payload.upperBound - pos else { throw Invalid.unsupported }
                    pos += bytes
                    dts += delta
                    left -= 1
                    sample += 1
                    // 长静帧的码率可能极低，按解码时间切分，绝不切开单个样本。
                    if j == perChunk || (dts - tick) * 5 >= scale {
                        guard chunks.count < 80_000 else { throw Invalid.unsupported }
                        chunks.append(Chunk(time: Double(tick) / Double(scale), source: start,
                                            bytes: pos - start, samples: sample - first))
                        first = sample
                        tick = dts
                        start = pos
                    }
                }
                previousEnd = pos
            }
            guard run == runs, sample == samples, timeRun == times, left == 0 else { throw Invalid.unsupported }
            return Track(kind: kind, parents: [root, trak, mdia, minf, stbl], stsc: stsc, co64: co64, chunks: chunks)
        }
    }

    init(header: Header, moov: Data) throws {
        guard moov.startIndex == 0, (128...6_291_456).contains(moov.count),
              moov.be32(0) == moov.count, moov[4..<8].elementsEqual("moov".utf8) else { throw Invalid.unsupported }
        let root = Box(name: "moov", range: 0..<moov.count)
        let parser = Parser(data: moov, payload: Int64(header.bytes.count)..<header.indexStart)
        let movie = try parser.children(root, allowed: ["mvhd", "trak", "udta"])
        let boxes = movie.filter { $0.name == "trak" }
        guard boxes.count == 2 else { throw Invalid.unsupported }
        let tracks = try boxes.map { try parser.track($0, root: root) }
        guard tracks[0].kind != tracks[1].kind else { throw Invalid.unsupported }
        // 两轨已分别验证有序。按物理位置归并，排除跨轨重叠。
        var other = 0
        for a in tracks[0].chunks {
            while other < tracks[1].chunks.count {
                let b = tracks[1].chunks[other]
                if b.source >= a.source + a.bytes { break }
                guard b.source + b.bytes <= a.source else { throw Invalid.unsupported }
                other += 1
            }
        }

        var cursor = Int64(header.bytes.count)
        var map: [Span] = []
        var pointers = [0, 0], offsets = [Data(), Data()]
        var distant = false
        while pointers[0] < tracks[0].chunks.count || pointers[1] < tracks[1].chunks.count {
            let i: Int
            if pointers[0] == tracks[0].chunks.count { i = 1 }
            else if pointers[1] == tracks[1].chunks.count { i = 0 }
            else {
                let a = tracks[0].chunks[pointers[0]], b = tracks[1].chunks[pointers[1]]
                if abs(a.source - b.source) > 64 * 1024 * 1024 { distant = true }
                i = a.time <= b.time ? 0 : 1
            }
            let c = tracks[i].chunks[pointers[i]]
            offsets[i].put64(cursor)
            map.append(Span(destination: cursor, source: c.source))
            cursor += c.bytes
            pointers[i] += 1
        }
        guard distant else { throw Invalid.unsupported }
        spans = map
        indexStart = cursor
        var head = Data(header.bytes.dropLast(8))
        head.put64(cursor - Int64(header.bytes.count) + 16)
        prefix = head

        // 仅替换 stsc、co64 和父盒长度，原样保留时间表、关键帧、编辑列表及解码配置。
        var patches: [(Range<Int>, Data)] = []
        var changes: [Int: Int] = [:]
        for (i, track) in tracks.enumerated() {
            var entries = Data(), last = 0
            for (j, c) in track.chunks.enumerated() where c.samples != last {
                entries.put32(j + 1)
                entries.put32(c.samples)
                entries.put32(1)
                last = c.samples
            }
            for (box, table, stride) in [(track.stsc, entries, 12), (track.co64, offsets[i], 8)] {
                var replacement = Data()
                replacement.put32(16 + table.count)
                replacement.append(contentsOf: box.name.utf8)
                replacement.put32(0)
                replacement.put32(table.count / stride)
                replacement.append(table)
                patches.append((box.range, replacement))
                for parent in track.parents {
                    changes[parent.start, default: 0] += replacement.count - box.size
                }
            }
        }
        for (start, delta) in changes {
            var size = Data()
            size.put32(Int(moov.be32(start)) + delta)
            patches.append((start..<start+4, size))
        }
        var rewritten = Data(), pos = 0
        for (range, value) in patches.sorted(by: { $0.0.lowerBound < $1.0.lowerBound }) {
            rewritten.append(moov[pos..<range.lowerBound])
            rewritten.append(value)
            pos = range.upperBound
        }
        rewritten.append(moov[pos...])
        index = rewritten
    }
}

private extension Data {
    func be32(_ offset: Int) -> UInt32 {
        withUnsafeBytes { UInt32(bigEndian: $0.loadUnaligned(fromByteOffset: offset, as: UInt32.self)) }
    }
    func be64(_ offset: Int) -> UInt64 {
        withUnsafeBytes { UInt64(bigEndian: $0.loadUnaligned(fromByteOffset: offset, as: UInt64.self)) }
    }
    mutating func put32(_ n: Int) {
        Swift.withUnsafeBytes(of: UInt32(n).bigEndian) { append(contentsOf: $0) }
    }
    mutating func put64(_ n: Int64) {
        Swift.withUnsafeBytes(of: n.bigEndian) { append(contentsOf: $0) }
    }
}
