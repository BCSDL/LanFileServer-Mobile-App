// Local-only test service. Every artifact, including the TLS identity, lives in a fresh temp directory.
import { execFileSync } from 'node:child_process';
import { X509Certificate } from 'node:crypto';
import { createReadStream, mkdtempSync, readFileSync, rmSync, statSync } from 'node:fs';
import { createServer } from 'node:https';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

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
        '-t', '6', ...args, path]);
    samples.set(ext, { path, mime, size: statSync(path).size });
}
const video = 'testsrc2=size=320x180:rate=24';
const h264 = ['-an', '-c:v', 'libx264', '-preset', 'ultrafast', '-g', '24', '-pix_fmt', 'yuv420p'];
sample('mp4', 'video/mp4', video, [...h264, '-movflags', '+faststart']);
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

const art = join(dir, 'with-art.mp3');
execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-i', samples.get('mp3').path,
    '-i', samples.get('mp4').path, '-map', '0:a:0', '-map', '1:v:0', '-frames:v', '1',
    '-c:a', 'copy', '-c:v', 'mjpeg', '-id3v2_version', '3', '-disposition:v', 'attached_pic', art]);
samples.set('cover', { path: art, mime: 'audio/mpeg', size: statSync(art).size });

const mediaId = '0123456789abcdef0123456789abcdef';
const videoTs = join(dir, 'video.ts');
const audioTs = join(dir, 'audio.ts');
execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-i', samples.get('mp4').path, '-c:v', 'copy', '-f', 'mpegts', videoTs]);
execFileSync('ffmpeg', ['-nostdin', '-loglevel', 'error', '-i', samples.get('m4a').path, '-c:a', 'copy', '-f', 'mpegts', audioTs]);
const audioId = 'a'.repeat(32);

const server = createServer({ key: readFileSync(pem), cert }, (req, res) => {
    const url = new URL(req.url, 'https://localhost');
    const done = status => { res.writeHead(status); res.end(); };
    if (url.pathname === '/api/ping') return done(200);
    if (url.pathname.startsWith('/api/media/')) {
        if (req.headers.authorization !== 'Bearer sample-only') return done(401);
        if (url.pathname === '/api/media/tracks' && req.method === 'GET') {
            if (url.searchParams.get('path') !== '/样片 #1+2.mkv') return done(400);
            return res.end(JSON.stringify({revision: mediaId, audio: [{id:'0', label:'English'}, {id:'1', label:'中文'}],
                subtitleOffsetLimitMs: 30000, subtitles: [{id:'s0', label:'中文'}, {id:'s1', label:'图形 · PGS'}]}));
        }
        if (url.pathname === '/api/media/start' && req.method === 'POST') {
            if (url.searchParams.get('rootId') !== 'test' || !url.searchParams.get('path')?.startsWith('/样片 #1+2.')) return done(400);
            const audio = url.searchParams.get('path').endsWith('.aiff');
            res.setHeader('Content-Type', 'application/json');
            const selected = url.searchParams.has('subtitle') || url.searchParams.has('audio');
            const offset = Number(url.searchParams.get('subtitleOffsetMs'));
            const subtitle = url.searchParams.get('subtitle') ?? '';
            if (selected && (url.searchParams.get('revision') !== mediaId || url.searchParams.get('audio') !== '1'
                || !((subtitle === 's0' && offset === 0) || (subtitle === 's1' && offset === -1200)))) return done(400);
            return res.end(JSON.stringify({id: audio ? audioId : mediaId, mode: audio ? 'audio' : selected ? 'video' : 'remux',
                audio: selected ? 1 : 0, subtitle, subtitleOffsetMs: offset}));
        }
        const [, , , id, part] = url.pathname.split('/');
        console.log('HLS', req.method, part);
        if (![mediaId, audioId].includes(id)) return done(404);
        if (req.method === 'DELETE') return done(204);
        if (part === 'index.m3u8') {
            res.setHeader('Content-Type', 'application/vnd.apple.mpegurl');
            return res.end('#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:6.000,\n0.ts\n#EXT-X-ENDLIST\n');
        }
        if (part !== '0.ts') return done(404);
        res.setHeader('Content-Type', 'video/mp2t');
        return res.end(readFileSync(id === audioId ? audioTs : videoTs));
    }
    if (url.pathname !== '/api/stream' || url.searchParams.get('rootId') !== 'test') return done(404);
    if (req.headers.authorization !== 'Bearer sample-only') return done(401);
    const ext = url.searchParams.get('path')?.match(/^\/样片 #1\+2\.([a-z0-9]+)$/)?.[1];
    if (ext === 'redirect') { res.setHeader('Location', '/api/ping'); return done(302); }
    if (ext === 'forbidden') return done(403);
    const file = samples.get(ext);
    if (!file) return done(404);
    const match = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range ?? '');
    const first = match ? Number(match[1]) : 0;
    const last = Math.min(match?.[2] ? Number(match[2]) : file.size - 1, file.size - 1);
    if (first > last) return done(416);
    res.setHeader('Accept-Ranges', 'bytes');
    res.setHeader('Content-Type', file.mime);
    res.setHeader('Content-Length', last - first + 1);
    res.setHeader('ETag', '"sample-v1"');
    if (match) res.setHeader('Content-Range', 'bytes ' + first + '-' + last + '/' + file.size);
    res.writeHead(match ? 206 : 200);
    const stream = createReadStream(file.path, { start: first, end: last });
    res.on('close', () => stream.destroy());
    stream.pipe(res);
    console.log(ext, res.statusCode, first, last);
});
server.listen(19847, '127.0.0.1', () => console.log('READY', pin));
const stop = () => { server.close(); server.closeAllConnections(); process.exit(0); };
process.on('SIGTERM', stop);
process.on('SIGINT', stop);
process.stdin.on('data', text => { if (text.toString().trim() === 'stop') stop(); });
setTimeout(stop, 15 * 60 * 1000).unref();
