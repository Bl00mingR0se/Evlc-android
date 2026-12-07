#!/usr/bin/env python3
"""Test media for the stress test, and the small web server that streams it to the emulator.

  stress_media.py prepare DIR           download (or, when that fails, generate) the test files into DIR and write
                                        DIR/SOURCES.txt: where every file came from and under which licence
  stress_media.py serve DIR PORT LOG    serve DIR on 0.0.0.0:PORT with range requests, a live MPEG-TS stream, a live HLS
                                        stream and a few broken ones, and log every request (with its User-Agent and
                                        Referer) to LOG. The emulator reaches the runner at http://10.0.2.2:PORT/

Everything that is generated is made by ffmpeg from synthetic signals, so it carries no licence. The downloads are small,
and only the test run uses them: nothing is stored in the repository.
"""
import http.server
import mimetypes
import os
import re
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

PORT_DEFAULT = 8080
UA = "E-VLC-stress-test/1.0 (+https://github.com/Bl00mingR0se/Evlc-android)"
FF = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y"]

# Real music, royalty free (Kevin MacLeod, incompetech.com, Creative Commons Attribution 4.0)
MUSIC = [
    ("music-1.mp3", "https://incompetech.com/music/royalty-free/mp3-royaltyfree/Sneaky%20Snitch.mp3",
     "Kevin MacLeod, Sneaky Snitch, CC BY 4.0 (incompetech.com)"),
    ("music-2.mp3", "https://incompetech.com/music/royalty-free/mp3-royaltyfree/Monkeys%20Spinning%20Monkeys.mp3",
     "Kevin MacLeod, Monkeys Spinning Monkeys, CC BY 4.0 (incompetech.com)"),
    ("music-3.mp3", "https://incompetech.com/music/royalty-free/mp3-royaltyfree/Fluffing%20a%20Duck.mp3",
     "Kevin MacLeod, Fluffing a Duck, CC BY 4.0 (incompetech.com)"),
]

# Short clips of Big Buck Bunny (Blender Foundation, Creative Commons Attribution 3.0, peach.blender.org)
VIDEO = [
    ("video-bbb-360.mp4", "https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/360/Big_Buck_Bunny_360_10s_2MB.mp4", 640, 360),
    ("video-bbb-720.mp4", "https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_5MB.mp4", 1280, 720),
]

# The live streams of the server (also used by the channel lists below)
# (FF[:4] is "ffmpeg -hide_banner -loglevel error": with FF[:3] the option "-loglevel" took "-re" as its level, ffmpeg stopped at
# once and the stream was an empty answer, which the first runs of the stress test took for a failure of the app)
TS_CMD = FF[:4] + ["-re", "-f", "lavfi", "-i", "testsrc2=size=480x270:rate=20", "-f", "lavfi", "-i",
                   "sine=frequency=440:sample_rate=44100", "-c:v", "libx264", "-preset", "ultrafast", "-tune",
                   "zerolatency", "-pix_fmt", "yuv420p", "-g", "40", "-c:a", "aac", "-b:a", "64k", "-f", "mpegts", "pipe:1"]


def run(cmd, timeout=300):
    try:
        done = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
        if done.returncode != 0:
            sys.stderr.write("failed: %s\n%s\n" % (" ".join(cmd[:6]), done.stdout.decode("utf-8", "replace")[-400:]))
        return done.returncode == 0
    except (OSError, subprocess.TimeoutExpired) as error:
        sys.stderr.write("failed: %s (%s)\n" % (" ".join(cmd[:6]), error))
        return False


def download(url, target, limit=60 * 1024 * 1024, budget=120):
    """True when the address was stored in target (at most limit bytes, at most budget seconds)."""
    part = target + ".part"
    try:
        request = urllib.request.Request(url, headers={"User-Agent": UA})
        started = time.time()
        with urllib.request.urlopen(request, timeout=30) as response, open(part, "wb") as out:
            total = 0
            while True:
                chunk = response.read(1 << 16)
                if not chunk:
                    break
                total += len(chunk)
                if total > limit or time.time() - started > budget:
                    raise ValueError("too big or too slow")
                out.write(chunk)
        os.replace(part, target)
        return os.path.getsize(target) > 20000
    except (OSError, ValueError, urllib.error.URLError) as error:
        sys.stderr.write("download failed: %s (%s)\n" % (url.split("?")[0][:80], error))
        if os.path.exists(part):
            os.remove(part)
        return False


def tone_mp3(path, seconds, rate=44100, channels=2, bitrate="128k", vbr=None, tags=None, cover=None):
    """A synthetic piece of music: two sines with a tremolo."""
    cmd = FF + ["-f", "lavfi", "-i", "sine=frequency=330:sample_rate=%d:duration=%d" % (rate, seconds),
                "-f", "lavfi", "-i", "sine=frequency=495:sample_rate=%d:duration=%d" % (rate, seconds)]
    if cover:
        cmd += ["-i", cover]
    cmd += ["-filter_complex", "[0:a][1:a]amix=inputs=2,tremolo=f=2:d=0.5[a]", "-map", "[a]"]
    if cover:
        cmd += ["-map", "2:v", "-c:v", "copy", "-id3v2_version", "3", "-metadata:s:v", "title=Cover"]
    cmd += ["-ac", str(channels), "-ar", str(rate), "-c:a", "libmp3lame"]
    cmd += ["-q:a", str(vbr)] if vbr is not None else ["-b:a", bitrate]
    for key, value in (tags or {}).items():
        cmd += ["-metadata", "%s=%s" % (key, value)]
    return run(cmd + [path])


def test_video(path, seconds, size, codec, audio, extra=()):
    cmd = FF + ["-f", "lavfi", "-i", "testsrc2=size=%s:rate=25:duration=%d" % (size, seconds),
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=%d" % seconds]
    cmd += list(extra) + ["-c:v"] + codec + ["-pix_fmt", "yuv420p", "-c:a"] + audio + ["-shortest", path]
    return run(cmd)


def loop_clip(source, target, times):
    """A 10 second clip played several times in a row, so that a test has time to rotate, pause and seek."""
    return run(FF + ["-stream_loop", str(times - 1), "-i", source, "-c", "copy", "-movflags", "+faststart", target])


def write_local_lists(root, port):
    base = "http://10.0.2.2:%d" % port
    channels = [
        ("local.one", "Local Test One", base + "/ts/live.ts"),
        ("local.two", "Local Test Two (Kodi headers)", base + "/hdr/live.ts|User-Agent=EVLC-Guide-Test&Referer=http%3A//example.test/"),
        ("local.three", "Local Test Three (HLS)", base + "/live/live.m3u8"),
        ("local.four", "Local Test Four (stalls)", base + "/stall.ts"),
        ("local.five", "Local Test Five (refused)", base + "/dead"),
    ]
    with open(os.path.join(root, "local.m3u"), "w", encoding="utf-8") as fh:
        fh.write("#EXTM3U\n")
        for cid, name, url in channels:
            fh.write('#EXTINF:-1 tvg-id="%s" tvg-name="%s" group-title="Local",%s\n%s\n' % (cid, name, name, url))
    # A listing with programmes around "now", for the Now and Next lines of the guide
    now = int(time.time()) - 2 * 3600
    stamp = lambda t: time.strftime("%Y%m%d%H%M%S +0000", time.gmtime(t))
    with open(os.path.join(root, "local.xml"), "w", encoding="utf-8") as fh:
        fh.write('<?xml version="1.0" encoding="UTF-8"?>\n<tv generator-info-name="evlc-stress-test">\n')
        for cid, name, _ in channels:
            fh.write('  <channel id="%s"><display-name>%s</display-name></channel>\n' % (cid, name))
        for cid, name, _ in channels:
            for i in range(8):
                fh.write('  <programme start="%s" stop="%s" channel="%s"><title lang="en">Test show %d on %s</title>'
                         '<desc lang="en">Made up for the stress test.</desc></programme>\n'
                         % (stamp(now + i * 3600), stamp(now + (i + 1) * 3600), cid, i + 1, name))
        fh.write("</tv>\n")


# Milkdrop presets for the visualizer step. They are written by this script (they carry no licence) and are small on
# purpose. "[preset00]" and key=value lines are what a ".milk" file is; per_frame_N / per_pixel_N lines are code that the
# engine compiles. The files that are not meant to be taken (or shown) are what the importer and the engine have to refuse.
MILK_SPIRAL = """[preset00]
fRating=3.000000
fDecay=0.980000
fVideoEchoZoom=1.000000
fVideoEchoAlpha=0.000000
nVideoEchoOrientation=0
nWaveMode=1
bAdditiveWaves=1
bWaveThick=1
fWaveAlpha=2.000000
fWaveScale=1.000000
fWaveSmoothing=0.600000
zoom=1.000000
rot=0.000000
cx=0.500000
cy=0.500000
warp=0.000000
wave_r=1.000000
wave_g=0.500000
wave_b=0.200000
wave_x=0.500000
wave_y=0.500000
ob_size=0.005000
ob_r=0.000000
ob_g=0.000000
ob_b=0.000000
ob_a=0.000000
ib_size=0.010000
ib_r=0.250000
ib_g=0.250000
ib_b=0.250000
ib_a=0.000000
per_frame_1=wave_r = 0.5 + 0.5*sin(time*1.1);
per_frame_2=wave_g = 0.5 + 0.5*sin(time*1.3 + 2);
per_frame_3=wave_b = 0.5 + 0.5*sin(time*1.7 + 4);
per_frame_4=rot = 0.03*sin(time*0.4);
per_frame_5=zoom = 1.02 + 0.02*sin(time*0.7) + 0.03*bass;
per_pixel_1=rot = rot + 0.05*sin(rad*6 - time);
"""

MILK_WAVES = """[preset00]
fRating=2.000000
fDecay=0.955000
nWaveMode=0
bWaveDots=0
fWaveAlpha=3.000000
fWaveScale=1.600000
fWaveSmoothing=0.750000
zoom=1.010000
warp=1.000000
fWarpAnimSpeed=1.000000
fWarpScale=1.000000
wave_r=0.300000
wave_g=0.800000
wave_b=1.000000
wave_x=0.500000
wave_y=0.500000
mv_a=0.000000
per_frame_1=wave_x = 0.5 + 0.2*sin(time*0.9);
per_frame_2=wave_y = 0.5 + 0.2*cos(time*0.7);
per_frame_3=q1 = mid + treb;
per_frame_4=warp = 1 + 2*bass_att;
per_frame_5=dx = 0.003*sin(time*0.5);
per_frame_6=dy = 0.003*cos(time*0.6);
"""

MILK_PIXELS = """[preset00]
fRating=2.500000
fDecay=0.990000
nWaveMode=5
fWaveAlpha=2.500000
fWaveScale=0.800000
fWaveSmoothing=0.500000
zoom=1.000000
rot=0.000000
ob_size=0.020000
ob_r=1.000000
ob_g=0.200000
ob_b=0.200000
ob_a=0.600000
ib_size=0.030000
ib_r=0.200000
ib_g=0.200000
ib_b=1.000000
ib_a=0.600000
per_frame_1=q1 = 0.5 + 0.5*sin(time*0.8);
per_frame_2=q2 = bass + mid;
per_frame_3=ob_r = 0.5 + 0.5*sin(time*1.2);
per_frame_4=ib_b = 0.5 + 0.5*cos(time*1.4);
per_pixel_1=zoom = 1.0 + 0.04*q1*sin(ang*4 + time);
per_pixel_2=dx = 0.004*sin(y*10 + time)*q2;
per_pixel_3=dy = 0.004*cos(x*10 + time)*q2;
"""

# The importer takes it (it is text with "[preset00]"), the engine cannot compile the code and refuses it
MILK_BROKEN = """[preset00]
fDecay=0.980000
zoom=1.000000
per_frame_1=wave_r = (0.5 + ;;; this is not valid code ((
"""


def tiny_png(path):
    """An 8 by 8 picture: a texture that a preset could ask for (the importer keeps pictures under their own names)."""
    import struct
    import zlib

    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF)

    rows = b"".join(b"\x00" + bytes((x * 32, y * 32, 128)[i] for x in range(8) for i in range(3)) for y in range(8))
    with open(path, "wb") as fh:
        fh.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 8, 8, 8, 2, 0, 0, 0))
                 + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def write_milk_presets(root):
    """The folder milk/ of the media: 4 presets that the importer takes (one of them the engine refuses), 3 files that it
    must skip, and a picture. Expected result of an import: 4 presets, 3 skipped files, 1 picture."""
    folder = os.path.join(root, "milk")
    os.makedirs(folder, exist_ok=True)
    files = {
        "a-broken.milk": MILK_BROKEN,
        "b-spiral.milk": MILK_SPIRAL,
        "c-waves.milk": MILK_WAVES,
        "d-pixels.milk": MILK_PIXELS,
        "not-a-preset.milk": "This is a text file, but not a Milkdrop preset.\n",
    }
    for name, text in files.items():
        with open(os.path.join(folder, name), "w", encoding="utf-8", newline="\n") as fh:
            fh.write(text)
    with open(os.path.join(folder, "binary.milk"), "wb") as fh:
        fh.write(b"\x00\x01\x02\x03[preset00]\nfDecay=0.98\n" + bytes(range(256)))
    with open(os.path.join(folder, "too-long.milk"), "w", encoding="utf-8", newline="\n") as fh:
        fh.write("[preset00]\n" + "// padding, so that the file is longer than the importer takes (256 KB)\n" * 4200)
    tiny_png(os.path.join(folder, "stress-texture.png"))


def prepare(root):
    os.makedirs(root, exist_ok=True)
    sources = []
    have_ffmpeg = subprocess.call(["ffmpeg", "-version"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) == 0
    if not have_ffmpeg:
        sys.stderr.write("ffmpeg is missing: only the downloads can be used\n")
    work = os.path.join(root, "_work")
    os.makedirs(work, exist_ok=True)

    cover = os.path.join(work, "cover.jpg")
    have_cover = have_ffmpeg and run(FF + ["-f", "lavfi", "-i", "testsrc2=size=300x300:rate=1", "-frames:v", "1", cover])

    # music: the real files when they can be downloaded, a generated piece of the same length otherwise
    for index, (name, url, licence) in enumerate(MUSIC, start=1):
        target = os.path.join(root, name)
        if download(url, target, limit=30 * 1024 * 1024):
            sources.append("%s | downloaded: %s | %s" % (name, url, licence))
        elif have_ffmpeg and tone_mp3(target, 60 + 20 * index, tags={"title": "Generated tone %d" % index, "artist": "E-VLC stress test"}):
            sources.append("%s | generated by ffmpeg (a download of %s failed) | no licence needed" % (name, url.split("/")[2]))
    if have_ffmpeg:
        if tone_mp3(os.path.join(root, "music-gen-tags.mp3"), 45, vbr=2, cover=cover if have_cover else None,
                    tags={"title": "Tags and cover", "artist": "E-VLC stress test", "album": "Stress", "track": "1", "genre": "Test"}):
            sources.append("music-gen-tags.mp3 | generated by ffmpeg: variable bit rate, ID3 tags%s | no licence needed" % (" and cover art" if have_cover else ""))
        if tone_mp3(os.path.join(root, "music-gen-mono.mp3"), 30, rate=22050, channels=1, bitrate="64k"):
            sources.append("music-gen-mono.mp3 | generated by ffmpeg: mono, 22 kHz, 64 kbit/s | no licence needed")
        # ten minutes of sound for the visualizer step, which has to have something to draw for the whole step
        if tone_mp3(os.path.join(root, "music-gen-long.mp3"), 600, vbr=6, tags={"title": "Long tone", "artist": "E-VLC stress test"}):
            sources.append("music-gen-long.mp3 | generated by ffmpeg: ten minutes, for the visualizer step | no licence needed")

    # video: real clips (looped to one minute) when they can be downloaded, generated otherwise
    for name, url, width, height in VIDEO:
        short = os.path.join(work, name)
        target = os.path.join(root, name)
        if download(url, short, limit=20 * 1024 * 1024) and have_ffmpeg and loop_clip(short, target, 6):
            sources.append("%s | downloaded: %s, played 6 times in a row | Big Buck Bunny, (c) Blender Foundation, CC BY 3.0 (peach.blender.org)" % (name, url))
        elif have_ffmpeg and test_video(target, 60, "%dx%d" % (width, height), ["libx264", "-preset", "veryfast"], ["aac", "-b:a", "96k"]):
            sources.append("%s | generated by ffmpeg (a download failed) | no licence needed" % name)
    if have_ffmpeg:
        if test_video(os.path.join(root, "video-gen-hevc.mp4"), 12, "480x270", ["libx265", "-preset", "ultrafast", "-x265-params", "log-level=error"], ["aac"]):
            sources.append("video-gen-hevc.mp4 | generated by ffmpeg: HEVC | no licence needed")
        if test_video(os.path.join(root, "video-gen-vp9.webm"), 12, "320x180", ["libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8"], ["libopus"]):
            sources.append("video-gen-vp9.webm | generated by ffmpeg: VP9 and Opus | no licence needed")
        srt = os.path.join(work, "subs.srt")
        with open(srt, "w", encoding="utf-8") as fh:
            fh.write("1\n00:00:01,000 --> 00:00:05,000\nFirst subtitle line\n\n2\n00:00:06,000 --> 00:00:10,000\nSecond line,\non two rows\n\n")
        if run(FF + ["-f", "lavfi", "-i", "testsrc2=size=480x270:rate=25:duration=14", "-f", "lavfi", "-i", "sine=frequency=550:sample_rate=44100:duration=14",
                     "-i", srt, "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-c:s", "srt", "-metadata:s:s:0", "language=eng",
                     os.path.join(root, "video-gen-subs.mkv")]):
            sources.append("video-gen-subs.mkv | generated by ffmpeg: H.264, AAC and an embedded subtitle track | no licence needed")
        # a short recording for the DVR browser
        if test_video(os.path.join(root, "rec-sample.ts"), 6, "320x180", ["libx264", "-preset", "veryfast"], ["aac"], extra=["-f", "mpegts"]):
            sources.append("rec-sample.ts | generated by ffmpeg: a short MPEG-TS, for the DVR browser | no licence needed")

    write_local_lists(root, PORT_DEFAULT)
    sources.append("local.m3u, local.xml | written by this script: five local channels and their programmes | no licence needed")
    write_milk_presets(root)
    sources.append("milk/ | written by this script: Milkdrop presets (one broken), files the importer must refuse, a small picture | no licence needed")
    for name in sorted(os.listdir(root)):
        path = os.path.join(root, name)
        if os.path.isfile(path):
            print("%-28s %10d bytes" % (name, os.path.getsize(path)))
    with open(os.path.join(root, "SOURCES.txt"), "w", encoding="utf-8") as fh:
        fh.write("\n".join(sources) + "\n")
    return 0


# ---- the server ---------------------------------------------------------------------------------------------------------

class Handler(http.server.BaseHTTPRequestHandler):
    root = "."
    logfile = "server.log"
    lock = threading.Lock()
    protocol_version = "HTTP/1.1"
    server_version = "EvlcStress/1.0"

    def log_message(self, fmt, *args):
        pass

    def note(self, what):
        line = "%s | %s %s | %s | ua=%s | referer=%s | origin=%s | range=%s" % (
            time.strftime("%H:%M:%S"), self.command, self.path, what, self.headers.get("User-Agent", "-"),
            self.headers.get("Referer", "-"), self.headers.get("Origin", "-"), self.headers.get("Range", "-"))
        with self.lock:
            with open(self.logfile, "a", encoding="utf-8") as fh:
                fh.write(line + "\n")

    def do_HEAD(self):
        self.answer(True)

    def do_GET(self):
        self.answer(False)

    def answer(self, head):
        path = urllib.parse.urlsplit(self.path).path
        if path in ("/ts/live.ts", "/hdr/live.ts"):
            return self.live_ts(head, stall=False)
        if path == "/stall.ts":
            return self.live_ts(head, stall=True)
        if path == "/dead":
            self.note("closed without an answer")
            self.close_connection = True
            return None
        if path.startswith("/status/"):
            code = int(path.rsplit("/", 1)[1]) if path.rsplit("/", 1)[1].isdigit() else 500
            self.note("status %d" % code)
            self.send_error(code)
            return None
        return self.static(path, head)

    def live_ts(self, head, stall):
        self.note("live stream" + (" that stalls" if stall else ""))
        self.send_response(200)
        self.send_header("Content-Type", "video/mp2t")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        if head:
            return
        proc = subprocess.Popen(TS_CMD, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        started = time.time()
        try:
            while True:
                data = proc.stdout.read1(16384)
                if not data:
                    break
                self.wfile.write(data)
                if stall and time.time() - started > 5:
                    time.sleep(40)
                    break
        except OSError:
            pass
        finally:
            proc.kill()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                pass

    def static(self, path, head):
        top = os.path.abspath(self.root)
        full = os.path.abspath(os.path.join(top, urllib.parse.unquote(path).lstrip("/")))
        if not full.startswith(top + os.sep) or not os.path.isfile(full):
            self.note("404")
            self.send_error(404)
            return
        size = os.path.getsize(full)
        start, end, status = 0, size - 1, 200
        wanted = self.headers.get("Range")
        match = re.match(r"bytes=(\d*)-(\d*)$", wanted.strip()) if wanted else None
        if match:
            first, last = match.groups()
            if first == "" and last != "":
                start = max(size - int(last), 0)
            elif first != "":
                start = int(first)
                end = min(int(last), size - 1) if last else size - 1
            if start >= size or start > end:
                self.note("416")
                self.send_response(416)
                self.send_header("Content-Range", "bytes */%d" % size)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            status = 206
        length = end - start + 1
        ctype = {".m3u8": "application/vnd.apple.mpegurl", ".ts": "video/mp2t", ".mkv": "video/x-matroska", ".m3u": "audio/x-mpegurl",
                 ".xml": "application/xml"}.get(os.path.splitext(full)[1].lower()) or mimetypes.guess_type(full)[0] or "application/octet-stream"
        self.note(str(status))
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if status == 206:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, size))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if head:
            return
        try:
            with open(full, "rb") as fh:
                fh.seek(start)
                left = length
                while left > 0:
                    chunk = fh.read(min(65536, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except OSError:
            pass


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64


def serve(root, port, logfile):
    Handler.root = root
    Handler.logfile = logfile
    open(logfile, "a").close()
    live = os.path.join(root, "live")
    os.makedirs(live, exist_ok=True)
    hls = subprocess.Popen(
        FF + ["-re", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=15", "-f", "lavfi", "-i", "sine=frequency=330:sample_rate=44100",
              "-c:v", "libx264", "-preset", "ultrafast", "-g", "30", "-sc_threshold", "0", "-pix_fmt", "yuv420p", "-c:a", "aac",
              "-b:a", "48k", "-f", "hls", "-hls_time", "2", "-hls_list_size", "6", "-hls_flags", "delete_segments+independent_segments",
              os.path.join(live, "live.m3u8")],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    server = Server(("0.0.0.0", port), Handler)
    signal.signal(signal.SIGTERM, lambda *_: threading.Thread(target=server.shutdown, daemon=True).start())
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        hls.kill()
        server.server_close()
    return 0


def main():
    if len(sys.argv) >= 3 and sys.argv[1] == "prepare":
        return prepare(sys.argv[2])
    if len(sys.argv) >= 5 and sys.argv[1] == "serve":
        return serve(sys.argv[2], int(sys.argv[3]), sys.argv[4])
    sys.stderr.write(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main())
