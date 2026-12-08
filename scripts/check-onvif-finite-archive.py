#!/usr/bin/env python3
"""Replay two finite local archive files returned by real paired ONVIF SOAP."""
import argparse
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import select
import shlex
import shutil
import socket
import subprocess
import tarfile
import tempfile
import time

HOST = "127.0.0.1"
MEDIA_ARCHIVE_SHA256 = "8143486d886cc2d5c76f98d687cfb2ee6daf947fd45989c9322c0618057dcf5b"
FFMPEG_VERSION = "7.1.5"
FFMPEG = "/usr/bin/ffmpeg"
FFPROBE = "/usr/bin/ffprobe"
WIDTH, HEIGHT, FPS, FRAMES = 160, 90, 6, 18
FRAME_BYTES = WIDTH * HEIGHT * 3
WINDOWS = (("red", "0xE02020", 0), ("blue", "0x2020E0", 2))


def check(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def output(command, timeout=12):
    result = subprocess.run(command, stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout)
    check(result.returncode == 0, f"{Path(command[0]).name} failed: {result.stderr.decode(errors='replace')[-1500:]}")
    return result.stdout


def relay_binary(archive, work):
    with archive.open("rb") as source:
        check(hashlib.file_digest(source, "sha256").hexdigest() == MEDIA_ARCHIVE_SHA256,
              "MediaMTX archive SHA-256 mismatch (required: official v1.15.2 Linux/amd64)")
    binary = work / "mediamtx"
    with tarfile.open(archive, "r:gz") as distribution:
        entry = distribution.getmember("mediamtx")
        check(entry.isfile() and 0 < entry.size < 100_000_000, "unexpected MediaMTX package layout")
        with distribution.extractfile(entry) as reader, binary.open("wb") as writer:
            shutil.copyfileobj(reader, writer)
    binary.chmod(0o700)
    return binary


def pin_codec_tools():
    for executable in (FFMPEG, FFPROBE):
        version = output([executable, "-version"], 5).decode(errors="replace").splitlines()[0]
        name = Path(executable).name
        check(re.match(rf"^{name} version {re.escape(FFMPEG_VERSION)}(?:[^0-9.]|$)", version) is not None,
              f"{name} must be the local pinned FFmpeg {FFMPEG_VERSION} build")


def generate_clip(color, destination):
    output([FFMPEG, "-hide_banner", "-v", "error", "-nostdin", "-filter_threads", "1",
            "-f", "lavfi", "-i", f"color=c={color}:size={WIDTH}x{HEIGHT}:rate={FPS}",
            "-an", "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast", "-tune", "zerolatency",
            "-g", "3", "-pix_fmt", "yuv420p", "-frames:v", str(FRAMES), str(destination)])
    probe = output([FFPROBE, "-hide_banner", "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=codec_name,width,height,nb_frames,duration",
                    "-of", "json", str(destination)])
    item, = json.loads(probe)["streams"]
    check(item["codec_name"] == "h264" and (item["width"], item["height"]) == (WIDTH, HEIGHT)
          and int(item["nb_frames"]) == FRAMES and float(item["duration"]) == 3,
          "pre-recorded clip does not match fixed H.264 fixture duration and frame count")
    fingerprint = hashlib.sha256(destination.read_bytes()).hexdigest()
    destination.chmod(0o400)
    return fingerprint


def raw_decode(location, remote):
    args = ["-rtsp_transport", "tcp", "-protocol_whitelist", "tcp,rtsp,rtp",
            "-analyzeduration", "150000", "-probesize", "32768"] if remote else []
    # No -t or -frames cap for the reader: it must finish when the finite publisher stops.
    blob = output([FFMPEG, "-hide_banner", "-v", "error", "-nostdin", "-filter_threads", "1",
                   "-threads", "1", *args, "-i", str(location), "-map", "0:v:0", "-an",
                   "-fps_mode", "passthrough", "-c:v", "rawvideo", "-threads", "1", "-pix_fmt",
                   "rgb24", "-f", "rawvideo", "pipe:1"])
    check(blob and len(blob) % FRAME_BYTES == 0, "reader did not return complete 160x90 RGB frames")
    return [blob[i:i + FRAME_BYTES] for i in range(0, len(blob), FRAME_BYTES)]


def relay_config(port, archives):
    lines = [
        "logLevel: info", "logDestinations: [stdout]", "api: false", "metrics: false",
        "pprof: false", "playback: false", "rtsp: true", f"rtspAddress: {HOST}:{port}",
        "rtspTransports: [tcp]", "rtmp: false", "hls: false", "webrtc: false", "srt: false",
        "authMethod: internal", "authInternalUsers:", '  - user: any', '    ips: [127.0.0.1]', "    permissions:",
    ]
    for name in archives:
        lines.extend([f"      - {{action: publish, path: recorded-{name}}}",
                      f"      - {{action: read, path: recorded-{name}}}"])
    lines.append("paths:")
    for name, clip in archives.items():
        target = f"rtsp://{HOST}:{port}/recorded-{name}"
        publish = shlex.join([FFMPEG, "-hide_banner", "-v", "error", "-nostdin", "-re",
                              "-i", str(clip), "-map", "0:v:0", "-an", "-c:v", "copy",
                              "-f", "rtsp", "-rtsp_transport", "tcp", target])
        wrapper = clip.with_name(f"publish-{name}.sh")
        marker = clip.with_name(f"publish-{name}.done")
        wrapper.write_text("set -eu\n" + publish + "\nprintf 'file-eof\\n' > " + shlex.quote(str(marker)) + "\n")
        lines.extend([f"  recorded-{name}:", "    source: publisher", "    overridePublisher: false",
                      "    runOnDemand: " + json.dumps(shlex.join(["/bin/sh", str(wrapper)])),
                      "    runOnDemandRestart: false", "    runOnDemandStartTimeout: 8s", "    runOnDemandCloseAfter: 2s"])
    return "\n".join(lines) + "\n"


def bound_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind((HOST, 0))
        return sock.getsockname()[1]


def connectable(port):
    try:
        with socket.create_connection((HOST, port), timeout=.5):
            return True
    except OSError:
        return False


def wait_for(predicate, reason, seconds=8):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(.1)
    raise RuntimeError(reason)


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=3)


def decode_window(uri, prepared_frames, dominant):
    actual = raw_decode(uri, remote=True)
    check(12 <= len(actual) <= FRAMES, "the finite publisher produced too few or excess frames")
    reference = {hashlib.sha256(frame).digest() for frame in prepared_frames}
    center = (HEIGHT // 2 * WIDTH + WIDTH // 2) * 3
    for frame in actual:
        check(hashlib.sha256(frame).digest() in reference, "RTSP decoded content differs from the prerecorded file")
        dominant_value = frame[center + dominant]
        check(dominant_value > 150 and all(dominant_value - frame[center + k] > 100 for k in range(3) if k != dominant),
              "RTSP data is not the expected color for this recording window")
    return len(actual)


def smoke(args, work):
    binary = relay_binary(args.mediamtx_archive, work)
    pin_codec_tools()
    clips, hashes, frames = {}, {}, {}
    for name, color, _ in WINDOWS:
        clip = work / f"{name}.mp4"
        clips[name] = clip
        hashes[name] = generate_clip(color, clip)
        frames[name] = raw_decode(clip, remote=False)
        check(len(frames[name]) == FRAMES, "local prepared archive file is not finite")
    check(hashes["red"] != hashes["blue"], "recording files must differ")
    port = bound_port()
    config = work / "relay.yml"
    config.write_text(relay_config(port, clips))
    log = work / "relay.log"
    scope_env = {name: val for name, val in os.environ.items() if not name.upper().startswith("MTX_")}
    expected = [f"rtsp://{HOST}:{port}/recorded-{name}" for name, _, _ in WINDOWS]

    with ExitStack() as stack:
        relay_log = stack.enter_context(log.open("wb"))
        relay = subprocess.Popen([binary, config], cwd=work, env=scope_env, stdout=relay_log, stderr=relay_log)
        stack.callback(stop, relay)
        wait_for(lambda: relay.poll() is None and f"listener opened on {HOST}:{port}" in log.read_text(errors="replace")
                 and connectable(port), "pinned relay did not open its own loopback RTSP port")
        probe_log = stack.enter_context((work / "soap-probe.log").open("wb"))
        child = subprocess.Popen([args.java, "-cp", args.classpath,
                                  "io.github.lunasaw.devicesimulator.onvif.PairedOnvifArchiveUriProbe", str(port)],
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=probe_log, text=True)
        stack.callback(stop, child)
        ready, _, _ = select.select([child.stdout], [], [], 12)
        check(bool(ready), "SOAP Search/GetReplayUri did not return")
        fields = child.stdout.readline().rstrip("\n").split("\t")
        check(fields == ["ONVIF_ARCHIVE_REPLAY", *expected, "EMPTY_NO_URI"], "unknown URI or empty search was not rejected")
        receipt = {}
        for (name, _, dominant), uri in zip(WINDOWS, fields[1:3]):
            count = decode_window(uri, frames[name], dominant)
            check(hashlib.sha256(clips[name].read_bytes()).hexdigest() == hashes[name], "pre-recorded data changed")
            marker = work / f"publish-{name}.done"
            wait_for(lambda: marker.exists() and marker.read_text() == "file-eof\n",
                     "publisher did not reach the finite recording's file EOF", seconds=3)
            start = "2026-01-01T00:00:00Z" if name == "red" else "2026-01-01T00:00:10Z"
            end = "2026-01-01T00:00:03Z" if name == "red" else "2026-01-01T00:00:13Z"
            receipt[name] = dict(codec="h264", width=WIDTH, height=HEIGHT, archiveFrames=FRAMES, decodedFrames=count,
                                 color=name, startUtc=start, endUtc=end, archiveSHA256=hashes[name], finite=True)
        out, _ = child.communicate(input="release\n", timeout=8)
        check(child.returncode == 0 and out.strip() == "ONVIF_ARCHIVE_RELEASED", "camera listeners were not released")
        stop(relay)
        readout = log.read_text(errors="replace")
        for name, _, _ in WINDOWS:
            check(readout.count(f"is publishing to path 'recorded-{name}'") == 1, "archive unexpectedly restarted")
            check(readout.count(f"is reading from path 'recorded-{name}'") == 1, "missing real RTSP reader")
        check("not-published-" not in readout and not connectable(port), "live fallback or surviving relay listener")
        receipt["relayObserved"] = [line for line in readout.splitlines()
                                    if "is publishing to path 'recorded-" in line or "is reading from path 'recorded-" in line]
        receipt["emptySearch"] = "no matching archive and no media open"
        receipt["released"] = dict(soapAndDiscovery=True, rtspRelay=True, finitePublishers=True)
        return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mediamtx-archive", required=True, type=Path)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="paired-onvif-archive-") as tmp:
        work = Path(tmp)
        try:
            print(json.dumps(smoke(args, work), sort_keys=True))
        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
            logs = {p.stem: p.read_text(errors="replace")[-4500:] for p in work.glob("*.log") if p.stat().st_size}
            raise SystemExit(f"{error}\n{json.dumps(logs, sort_keys=True)}") from error


if __name__ == "__main__":
    main()
