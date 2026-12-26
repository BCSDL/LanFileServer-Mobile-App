// Local-only test service. Every artifact, including the TLS identity, lives in a fresh temp directory.
import { execFileSync } from 'node:child_process';
import { X509Certificate } from 'node:crypto';
import { openSync, closeSync, writeSync, appendFileSync, writeFileSync, createReadStream, mkdtempSync, readFileSync, rmSync, statSync } from 'node:fs';
import { createServer } from 'node:https';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { Readable } from 'node:stream';

const dir = mkdtempSync(join(tmpdir(), 'lan-media-'));
process.on('exit', () => rmSync(dir, { recursive: true, force: true }));
const pem = join(dir, 'test.pem');
execFileSync(process.env.OPENSSL || 'openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes',
    '-subj', '/CN=localhost', '-days', '1', '-keyout', pem, '-out', join(dir, 'cert.pem')], { stdio: 'pipe' });
const cert = readFileSync(join(dir, 'cert.pem'));
const pin = new X509Certificate(cert).fingerprint256.replaceAll(':', '').toLowerCase();
const samples = new Map();
function sample(ext, mime, input, args) {
    const path = join(dir, 'sample.' + ext);
    execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-f', 'lavfi', '-i', input,
        '-t', ext === 'mp4' && process.argv.includes('--high-rate') ? '20' : '6', ...args, path]);
    samples.set(ext, { path, mime, size: statSync(path).size });
}
const video = 'testsrc2=size=320x180:rate=24';
const h264 = ['-an', '-c:v', 'libx264', '-preset', 'ultrafast', '-g', '24', '-pix_fmt', 'yuv420p'];
if (process.argv.includes('--high-rate')) {
    sample('mp4', 'video/mp4', 'testsrc2=size=1920x1080:rate=30', [...h264, '-b:v', '70M',
        '-minrate', '70M', '-maxrate', '70M', '-bufsize', '70M', '-x264-params', 'nal-hrd=cbr',
        '-movflags', '+faststart']);
} else {
    sample('mp4', 'video/mp4', video, [...h264, '-movflags', '+faststart']);
}
if (process.argv.includes('--apple')) {
    const tone = join(dir, 'tone.mp4');
    execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-f', 'lavfi', '-i', video,
        '-f', 'lavfi', '-i', 'sine=frequency=440:sample_rate=44100',
        '-vf', "drawbox=color=black:t=fill:enable='between(t,28,41)'",
        '-af', "volume=0:enable='between(t,12,16)'", '-t', '76', ...h264.slice(1),
        '-c:a', 'aac', '-ac', '2', '-b:a', '192k', tone]);
    samples.set('tone', { path: tone, mime: 'video/mp4', size: statSync(tone).size });
    sample('pipeline', 'video/mp4', 'testsrc2=size=640x360:rate=30', [...h264, '-b:v', '64M',
        '-minrate', '64M', '-maxrate', '64M', '-bufsize', '64M', '-x264-params', 'nal-hrd=cbr',
        '-movflags', '+faststart', '-f', 'mp4']);
}
sample('mov', 'video/quicktime', video, h264);
sample('mkv', 'video/x-matroska', video, h264);
sample('webm', 'video/webm', video, ['-an', '-c:v', 'libvpx', '-deadline', 'realtime', '-g', '24']);
sample('avi', 'video/x-msvideo', video, ['-an', '-c:v', 'mpeg4']);
sample('3gp', 'video/3gpp', video, h264);
for (const [ext, mime, codec] of [
    ['m4a', 'audio/mp4', 'aac'], ['aac', 'audio/aac', 'aac'], ['mp3', 'audio/mpeg', 'libmp3lame'],
    ['wav', 'audio/wav', 'pcm_s16le'], ['flac', 'audio/flac', 'flac'], ['ogg', 'audio/ogg', 'libvorbis'],
    ['opus', 'audio/ogg', 'libopus'], ['aiff', 'audio/aiff', 'pcm_s16be'],
]) {
    if (process.argv.includes('--apple') && ext === 'ogg') continue;
    sample(ext, mime, 'anullsrc=r=48000:cl=stereo', ['-vn', '-c:a', codec]);
}

// Put the generated AAC chunks in a second, distant mdat so small audio reads alternate
// with sequential video reads. Only the audio track's stco table is relocated.
if (process.argv.includes('--apple') || process.argv.includes('--split')) {
    const split = join(dir, 'split.mp4');
    execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=30',
        '-f', 'lavfi', '-i', 'anoisesrc=color=pink:amplitude=0.01:seed=9:sample_rate=48000', '-t', '20',
        ...h264.slice(1), '-b:v', '36M', '-minrate', '36M', '-maxrate', '36M', '-bufsize', '36M',
        '-x264-params', 'nal-hrd=cbr', '-c:a', 'aac', '-b:a', '192k', '-movflags', '+faststart', split]);
    const data = readFileSync(split);
    const normal = join(dir, 'normal.mp4');
    writeFileSync(normal, data);
    samples.set('normal', { path: normal, mime: 'video/mp4', size: data.length });
    function boxes(from, end) {
        for (let pos = from; pos + 8 <= end;) {
            const size = data.readUInt32BE(pos);
            if (size < 8 || pos + size > end) throw Error('Invalid synthetic MP4');
            const name = data.toString('ascii', pos + 4, pos + 8);
            if (['moov','trak','mdia','minf','stbl'].includes(name)) boxes(pos + 8, pos + size);
            if (name === 'hdlr') audio = data.toString('ascii', pos + 16, pos + 20) === 'soun';
            if (audio && name === 'stco') {
                count = data.readUInt32BE(pos + 12);
                for (let i = 0; i < count; i++) {
                    const at = pos + 16 + i * 4;
                    data.writeUInt32BE(data.readUInt32BE(at) + delta, at);
                }
            }
            pos += size;
        }
    }
    const start = data.indexOf('mdat') - 4;
    const delta = data.length - start;
    if (start < 0 || data.readUInt32BE(start) !== delta) throw Error('Unexpected fixture layout');
    let count = 0, audio = false;
    boxes(0, start);
    if (count < 20) throw Error('Missing AAC chunk offsets');
    writeFileSync(split, data);
    appendFileSync(split, data.subarray(start));
    samples.set('split', { path: split, mime: 'video/mp4', size: 2 * delta + start });
}

if (process.argv.includes('--apple')) {
    // Keep the original visual chunks. Pack AAC chunks at 3 GiB in a separate mdat;
    // a sparse "free" box avoids writing gigabytes of filler on the CI worker.
    const long = join(dir, 'apart.mp4');
    execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=60',
        '-f', 'lavfi', '-i', 'anoisesrc=color=pink:amplitude=0.01:seed=22:sample_rate=48000', '-t', '166',
        ...h264.slice(1), '-b:v', '36M', '-minrate', '36M', '-maxrate', '36M', '-bufsize', '36M',
        '-x264-params', 'nal-hrd=cbr', '-c:a', 'aac', '-b:a', '192k', '-movflags', '+faststart', long]);
    const bytes = readFileSync(long);
    const track = {};
    function locate(begin, end, inSound = false) {
        for (let p = begin; p + 8 <= end;) {
            const n = bytes.readUInt32BE(p);
            if (n < 8 || p + n > end) throw Error('Malformed MP4 box');
            const type = bytes.toString('ascii', p + 4, p + 8);
            if (type === 'hdlr') inSound = bytes.toString('ascii', p + 16, p + 20) === 'soun';
            if (['moov', 'trak', 'mdia', 'minf', 'stbl'].includes(type)) locate(p + 8, p + n, inSound);
            if (inSound && ['stco', 'stsc', 'stsz'].includes(type)) track[type] = p;
            p += n;
        }
    }
    locate(0, bytes.length);
    const {stco, stsc, stsz} = track;
    const num = p => bytes.readUInt32BE(p);
    if (!stco || !stsz || !stsc || num(stsz + 12) !== 0) throw Error('Missing variable AAC sample table');
    const far = 3 * 1024 ** 3;
    const chunks = [];
    let sampleIndex = 0, entry = 0, dest = far + 8;
    for (let i = 0; i < num(stco + 12); ++i) {
        if (entry + 1 < num(stsc + 12) && num(stsc + 16 + (entry + 1) * 12) === i + 1) ++entry;
        let size = 0;
        for (let j = 0; j < num(stsc + 20 + entry * 12); ++j) size += num(stsz + 20 + 4 * sampleIndex++);
        const p = stco + 16 + 4 * i;
        const old = num(p);
        chunks.push(bytes.subarray(old, old + size));
        bytes.writeUInt32BE(dest, p);
        dest += size;
    }
    if (sampleIndex !== num(stsz + 16) || dest <= far + 8) throw Error('Incomplete AAC track');
    const fd = openSync(long, 'r+');
    try {
        const header = Buffer.alloc(8);
        header.writeUInt32BE(far - bytes.length);
        header.write('free', 4);
        writeSync(fd, header, 0, 8, bytes.length);
        header.writeUInt32BE(dest - far);
        header.write('mdat', 4);
        writeSync(fd, header, 0, 8, far);
        const packed = Buffer.concat(chunks);
        writeSync(fd, packed, 0, packed.length, far + 8);
        writeSync(fd, bytes, 0, stco + 16 + 4 * num(stco + 12), 0);
    } finally { closeSync(fd); }
    samples.set('apart', { path: long, mime: 'video/mp4', size: dest });
}

// A tail index, distant video and AAC chunks, and a low-byte-rate black interval.
// Serve the large free boxes virtually: never allocate a multi-GiB test file.
if (process.argv.includes('--apple') || process.argv.includes('--split')) {
    const path = join(dir, 'black.mp4');
    execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=60',
        '-f', 'lavfi', '-i', 'anullsrc=r=44100:cl=stereo',
        '-t', '46', '-vf', "drawbox=color=black:t=fill:enable='between(t,21,33.6)'",
        '-c:v', 'libx264', '-profile:v', 'main', '-preset', 'veryfast', '-bf', '2', '-g', '150',
        '-pix_fmt', 'yuv420p', '-crf', '17', '-c:a', 'aac', '-b:a', '192k', path]);
    const bytes = readFileSync(path);
    const far = 5651129711;
    const box = (name, body) => {
        const head = Buffer.alloc(8);
        head.writeUInt32BE(body.length + 8);
        head.write(name, 4);
        return Buffer.concat([head, body]);
    };
    const chunks = [];
    const packed = process.argv.includes('--apple');
    const start = bytes.indexOf('mdat') - 4;
    const index = start + bytes.readUInt32BE(start);
    if (start < 0 || bytes.toString('ascii', index + 4, index + 8) !== 'moov') throw Error('Expected tail index');
    const ftyp = bytes.subarray(0, bytes.readUInt32BE(0));
    const payload = ftyp.length + 16;
    // Repack whole samples only. The video chunk covering the black interval holds
    // 749 frames at 60 Hz, while the corresponding audio is in short chunks 5.65 GB away.
    function packedTables(begin, end, videoTrack) {
        const tables = {};
        for (let p = begin; p < end;) {
            const size = bytes.readUInt32BE(p);
            if (size < 8 || p + size > end) throw Error('Bad synthetic table');
            tables[bytes.toString('ascii', p + 4, p + 8)] = p;
            p += size;
        }
        const { stsc, stco, stsz } = tables;
        const num = p => bytes.readUInt32BE(p);
        const samples = [], count = num(stsz + 16);
        if (num(stsz + 12) !== 0) throw Error('Expected variable sample sizes');
        for (let i = 0, run = 0; i < num(stco + 12); ++i) {
            if (run + 1 < num(stsc + 12) && num(stsc + 28 + run * 12) === i + 1) ++run;
            let pos = num(stco + 16 + i * 4);
            for (let j = 0; j < num(stsc + 20 + run * 12); ++j) {
                const size = num(stsz + 20 + samples.length * 4);
                samples.push(bytes.subarray(pos, pos + size));
                pos += size;
            }
        }
        if (samples.length !== count) throw Error('Incomplete samples');
        let offset = payload + (videoTrack ? far : 0);
        chunks.push([offset, Buffer.concat(samples)]);
        const offsets = [], runs = [];
        for (let i = 0, last = 0; i < count;) {
            const n = Math.min(count - i, videoTrack ? (i === 1260 ? 749 : 12) : 8);
            if (n !== last) runs.push([offsets.length + 1, n, 1]);
            last = n;
            offsets.push(offset);
            for (let j = 0; j < n; j++) offset += samples[i++].length;
        }
        const a = Buffer.alloc(8 + offsets.length * 8);
        a.writeUInt32BE(offsets.length, 4);
        offsets.forEach((v, i) => a.writeBigUInt64BE(BigInt(v), 8 + 8 * i));
        const b = Buffer.alloc(8 + runs.length * 12);
        b.writeUInt32BE(runs.length, 4);
        runs.flat().forEach((v, i) => b.writeUInt32BE(v, 8 + 4 * i));
        return { stsc: box('stsc', b), stco: box('co64', a) };
    }
    let shifted = false;
    function rewrite(begin, end, videoTrack = false, tables = {}) {
        const parts = [];
        for (let p = begin; p < end;) {
            const size = bytes.readUInt32BE(p);
            if (size < 8 || p + size > end) throw Error('Bad synthetic box');
            const name = bytes.toString('ascii', p + 4, p + 8);
            if (name === 'hdlr') videoTrack = bytes.toString('ascii', p + 16, p + 20) === 'vide';
            if (['moov','trak','mdia','minf','stbl'].includes(name)) {
                const replacement = packed && name === 'stbl' ? packedTables(p + 8, p + size, videoTrack) : {};
                parts.push(box(name, rewrite(p + 8, p + size, videoTrack, replacement)));
            } else if (tables[name]) {
                parts.push(tables[name]);
                shifted = true;
            } else if (name === 'stco' && videoTrack) {
                const count = bytes.readUInt32BE(p + 12);
                const table = Buffer.alloc(8 + count * 8);
                table.writeUInt32BE(count, 4);
                for (let n = 0; n < count; n++) {
                    const offset = bytes.readUInt32BE(p + 16 + n * 4);
                    table.writeBigUInt64BE(BigInt(offset + far), 8 + 8 * n);
                }
                parts.push(box('co64', table));
                shifted = true;
            } else {
                parts.push(bytes.subarray(p, p + size));
            }
            p += size;
        }
        return Buffer.concat(parts);
    }
    const moov = rewrite(index, bytes.length);
    if (!shifted) throw Error('Missing video offsets');
    if (packed) {
        const mdat = Buffer.alloc(16);
        mdat.writeUInt32BE(1);
        mdat.write('mdat', 4);
        mdat.writeBigUInt64BE(BigInt(far + index - ftyp.length), 8);
        const header = Buffer.concat([ftyp, mdat]);
        chunks.push([0, header], [far + index, moov]);
        chunks.sort(([a], [b]) => a - b);
        if (chunks.length !== 4 || chunks[2][0] + chunks[2][1].length > far + index) throw Error('Bad layout');
        if (process.env.MEDIA_CHECK_DIR) {
            for (const [name, content] of Object.entries({
                header, moov, audio: chunks[1][1], video: chunks[2][1], original: bytes, length: String(far + index + moov.length),
            })) writeFileSync(join(process.env.MEDIA_CHECK_DIR, name), content);
        }
    } else {
        chunks.push([0, bytes.subarray(0, index)]);
        for (let offset = index; offset < far + start;) {
            const filler = Buffer.alloc(8);
            const size = Math.min(3 * 1024 ** 3, far + start - offset);
            filler.writeUInt32BE(size);
            filler.write('free', 4);
            chunks.push([offset, filler]);
            offset += size;
        }
        chunks.push([far + start, bytes.subarray(start, index)], [far + index, moov]);
    }
    function* range(first, last) {
        for (const [pos, body] of chunks) {
            if (first > last) break;
            if (pos + body.length <= first) continue;
            while (first < pos && first <= last) {
                const size = Math.min(pos - first, last - first + 1, 65536);
                yield Buffer.alloc(size);
                first += size;
            }
            while (first < pos + body.length && first <= last) {
                const size = Math.min(pos + body.length - first, last - first + 1, 65536);
                yield body.subarray(first - pos, first - pos + size);
                first += size;
            }
        }
    }
    samples.set('black', { range, mime: 'video/mp4', size: far + index + moov.length });
}

const art = join(dir, 'with-art.mp3');
execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-i', samples.get('mp3').path,
    '-i', samples.get('mp4').path, '-map', '0:a:0', '-map', '1:v:0', '-frames:v', '1',
    '-c:a', 'copy', '-c:v', 'mjpeg', '-id3v2_version', '3', '-disposition:v', 'attached_pic', art]);
samples.set('cover', { path: art, mime: 'audio/mpeg', size: statSync(art).size });

const interrupted = new Set();
let gate, overlapped = false;
let splitRequests = 0, splitBytes = 0, longRequests = 0, longBytes = 0;
const longSpans = [], splitSpans = [];
function uniqueBytes(spans) {
    let end = 0, unique = 0;
    for (const [a, b] of [...spans].sort((x, y) => x[0] - y[0])) {
        unique += Math.max(0, b - Math.max(end, a));
        end = Math.max(end, b);
    }
    return unique;
}
const androidStats = new Map();
const server = createServer({ key: readFileSync(pem), cert }, (req, res) => {
    const url = new URL(req.url, 'https://localhost');
    const done = status => { res.writeHead(status); res.end(); };
    if (url.pathname === '/apart-stats') return res.end(JSON.stringify([longRequests, longBytes, uniqueBytes(longSpans)]));
    if (url.pathname === '/split-stats') return res.end(JSON.stringify([splitRequests, splitBytes, uniqueBytes(splitSpans)]));
    if (url.pathname === '/pipeline-result') return done(overlapped ? 204 : 409);
    if (url.pathname === '/api/ping') return done(200);
    if (url.pathname !== '/api/stream' || url.searchParams.get('rootId') !== 'test') return done(404);
    if (req.headers.authorization !== 'Bearer sample-only') return done(401);
    const ext = url.searchParams.get('path')?.match(/^\/样片 #1\+2\.([a-z0-9]+)$/)?.[1];
    if (ext === 'redirect') { res.setHeader('Location', '/api/ping'); return done(302); }
    if (ext === 'forbidden') return done(403);
    // Retain the request until the client cancels it or its deadline expires.
    if (ext === 'slow' && process.argv.includes('--apple')) {
        console.log('slow pending');
        res.on('close', () => console.log('slow closed'));
        return;
    }
    const fixture = process.argv.includes('--apple') && ['busy','short','changed'].includes(ext);
    const file = samples.get(fixture ? 'mp4' : ext);
    if (!file) return done(404);
    const match = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range ?? '');
    const first = match ? Number(match[1]) : 0;
    const last = Math.min(match?.[2] ? Number(match[2]) : file.size - 1, file.size - 1);
    if (first > last) return done(416);
    const payload = fixture && last - first > 1;
    if (payload && ext === 'busy' && !interrupted.has(ext)) {
        interrupted.add(ext);
        res.setHeader('Retry-After', '1');
        return done(429);
    }
    res.setHeader('Accept-Ranges', 'bytes');
    if (['apart', 'pipeline', 'black'].includes(ext)) res.setHeader('X-LFS-Session-Cache', 'allow');
    res.setHeader('Content-Type', file.mime);
    res.setHeader('Content-Length', last - first + 1);
    res.setHeader('ETag', payload && ext === 'changed' ? '"sample-v2"' : '"sample-v1"');
    if (match) res.setHeader('Content-Range', 'bytes ' + first + '-' + last + '/' + file.size);
    res.writeHead(match ? 206 : 200);
    if (payload && ext === 'short' && !interrupted.has(ext)) {
        interrupted.add(ext);
        res.write(readFileSync(file.path).subarray(first, first + 2048));
        setTimeout(() => res.destroy(), 100);
        return;
    }
    // Hold the first range open after 1 MiB. A second range should arrive while it is in flight.
    if (ext === 'pipeline' && last - first > 1024 * 1024) {
        if (first === 0 && !interrupted.has(ext)) {
            interrupted.add(ext);
            const prefix = createReadStream(file.path, { start: 0, end: 1024 * 1024 - 1 });
            const resume = () => {
                if (gate !== resume) return;
                gate = null;
                if (res.destroyed) return;
                const tail = () => {
                    if (res.destroyed) return;
                    const rest = createReadStream(file.path, { start: 1024 * 1024, end: last });
                    res.on('close', () => rest.destroy());
                    rest.pipe(res);
                };
                if (prefix.readableEnded) tail();
                else prefix.once('end', tail);
            };
            gate = resume;
            prefix.pipe(res, { end: false });
            res.on('close', () => { if (gate === resume) gate = null; prefix.destroy(); });
            setTimeout(resume, 1800).unref();
            return;
        }
        if (gate && first === 8 * 1024 * 1024 && req.headers['if-range'] === '"sample-v1"') {
            overlapped = true;
            console.log('Adjacent range started before original range finished');
            gate();
        }
    }
    const stream = file.range ? Readable.from(file.range(first, last), { objectMode: false }) :
        createReadStream(file.path, { start: first, end: last });
    if (ext === 'apart') {
        longRequests++;
        const span = [first, first];
        longSpans.push(span);
        stream.on('data', chunk => { longBytes += chunk.length; span[1] += chunk.length; });
    }
    if (ext === 'split' || (ext === 'normal' && process.argv.includes('--split'))) {
        splitRequests++;
        const stats = androidStats.get(ext) ?? { requests: 0, bytes: 0 };
        stats.requests++;
        androidStats.set(ext, stats);
        const span = [first, first];
        splitSpans.push(span);
        stream.on('data', chunk => {
            splitBytes += chunk.length;
            stats.bytes += chunk.length;
            span[1] += chunk.length;
        });
    }
    res.on('close', () => stream.destroy());
    stream.pipe(res);
    console.log(ext, res.statusCode, first, last);
});
server.listen(19847, '127.0.0.1', () => console.log('READY', pin));
const stop = () => {
    if (process.argv.includes('--split')) {
        for (const [kind, stats] of androidStats) console.log('SUMMARY', kind, stats.requests, stats.bytes);
    }
    server.close();
    server.closeAllConnections();
    process.exit(0);
};
process.on('SIGTERM', stop);
process.on('SIGINT', stop);
process.stdin.on('data', text => { if (text.toString().trim() === 'stop') stop(); });
setTimeout(stop, 15 * 60 * 1000).unref();
