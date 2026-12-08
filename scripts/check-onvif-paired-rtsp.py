#!/usr/bin/env python3
"""Opt-in one-camera Media1 GetStreamUri -> real RTSP/H.264 decode on loopback."""
import argparse
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import select
import shutil
import socket
import subprocess
import tarfile
import tempfile
import time

HOST = "127.0.0.1"
MEDIAMTX_SHA256 = "8143486d886cc2d5c76f98d687cfb2ee6daf947fd45989c9322c0618057dcf5b"
FFMPEG_VERSION = "7.1.5"
FRAMES = 3
PROFILES = (
    ("main", 160, 96, "0xE02020", 0),
    ("sub", 128, 80, "0x2020E0", 2),
)
FIXTURE = Path(__file__).resolve().parent / "fixtures" / "onvif-mediamtx.yml"


def require(ok, description):
    if not ok:
        raise RuntimeError(description)


def checked(args, timeout=12):
    p = subprocess.run(args, stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout, check=False)
    require(p.returncode == 0, f"{Path(args[0]).name} failed: {p.stderr.decode(errors='replace').strip()}")
    return p.stdout


def pin_ffmpeg(binary, tool):
    first = checked([binary, "-version"], 5).decode(errors="replace").splitlines()[0]
    require(re.match(rf"^{tool} version {re.escape(FFMPEG_VERSION)}(?:[^0-9.]|$)", first) is not None,
            f"{tool} must be the locally pinned FFmpeg {FFMPEG_VERSION} build")


def relay_binary(archive, temp):
    with archive.open("rb") as source:
        require(hashlib.file_digest(source, "sha256").hexdigest() == MEDIAMTX_SHA256,
                "MediaMTX archive must match the pinned official v1.15.2 Linux/amd64 SHA-256")
    destination = temp / "mediamtx"
    with tarfile.open(archive, "r:gz") as package:
        entry = package.getmember("mediamtx")
        require(entry.isfile() and 0 < entry.size < 100_000_000, "unexpected MediaMTX binary member")
        with package.extractfile(entry) as data, destination.open("wb") as target:
            shutil.copyfileobj(data, target)
    destination.chmod(0o700)
    return str(destination)


def free_tcp_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind((HOST, 0))
        return s.getsockname()[1]


def connectable(port):
    try:
        with socket.create_connection((HOST, port), timeout=.5):
            return True
    except OSError:
        return False


def describe(port, uri):
    with socket.create_connection((HOST, port), timeout=1.5) as s:
        s.settimeout(1.5)
        s.sendall(f"DESCRIBE {uri} RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\n\r\n".encode("ascii"))
        with s.makefile("rb") as response:
            parts = response.readline(512).split()
            require(len(parts) >= 2 and parts[0] == b"RTSP/1.0", "invalid local RTSP status")
            return int(parts[1])


def wait_for(check, description, seconds=8):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if check():
            return
        time.sleep(.1)
    raise RuntimeError(description)


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=4)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=4)


def start(stack, root, name, argv, **kwargs):
    log = stack.enter_context((root / f"{name}.log").open("wb"))
    process = subprocess.Popen(argv, stderr=log, **kwargs)
    stack.callback(stop, process)
    return process


def publisher(ffmpeg, width, height, color, uri):
    return [ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "error", "-filter_threads", "1",
            "-re", "-f", "lavfi", "-i", f"color=c={color}:size={width}x{height}:rate=5",
            "-t", "90", "-an", "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
            "-threads", "1", "-g", "5", "-pix_fmt", "yuv420p",
            "-f", "rtsp", "-rtsp_transport", "tcp", uri]


def decode(ffmpeg, ffprobe, uri, width, height, dominant):
    transport = ["-rtsp_transport", "tcp", "-protocol_whitelist", "tcp,rtsp,rtp"]
    probe = checked([ffprobe, "-hide_banner", "-v", "error", *transport, "-select_streams", "v:0",
                     "-show_entries", "stream=codec_name,width,height", "-of", "json", uri])
    require(json.loads(probe)["streams"] == [dict(codec_name="h264", width=width, height=height)],
            "advertised RTSP source does not contain the expected H.264 profile")
    raw = checked([ffmpeg, "-hide_banner", "-nostdin", "-v", "error", "-filter_threads", "1",
                   "-threads", "1", *transport, "-i", uri, "-map", "0:v:0", "-an",
                   "-frames:v", str(FRAMES), "-pix_fmt", "rgb24", "-c:v", "rawvideo",
                   "-threads", "1", "-f", "rawvideo", "pipe:1"])
    frame_bytes = width * height * 3
    require(len(raw) == FRAMES * frame_bytes, "decoder did not produce all three complete RGB frames")
    for frame in range(FRAMES):
        center = (height // 2 * width + width // 2) * 3
        rgb = raw[frame * frame_bytes + center:frame * frame_bytes + center + 3]
        require(rgb[dominant] > 150 and all(rgb[dominant] - rgb[i] > 100 for i in range(3) if i != dominant),
                "decoded RGB frame is not the expected main/sub synthetic payload")
    return dict(codec="h264", width=width, height=height, decodedFrames=FRAMES,
                pixelEvidence="red" if dominant == 0 else "blue")


def smoke(args, temp):
    binary = relay_binary(args.mediamtx_archive, temp)
    pin_ffmpeg(args.ffmpeg, "ffmpeg")
    pin_ffmpeg(args.ffprobe, "ffprobe")
    port = free_tcp_port()
    config = temp / "mediamtx.yml"
    config.write_text(FIXTURE.read_text().replace("__PORT__", str(port)))
    # MediaMTX environment overrides must not expand this fixture's listener or protocol scope.
    relay_env = {key: value for key, value in os.environ.items() if not key.upper().startswith("MTX_")}
    sources = [f"rtsp://{HOST}:{port}/synthetic-{profile[0]}" for profile in PROFILES]

    with ExitStack() as stack:
        relay_path = temp / "relay-output.log"
        relay_log = stack.enter_context(relay_path.open("wb"))
        relay = start(stack, temp, "relay", [binary, str(config)], stdout=relay_log, env=relay_env, cwd=temp)
        own_listener = f"listener opened on {HOST}:{port}"
        wait_for(lambda: relay.poll() is None and own_listener in relay_path.read_text(errors="replace")
                 and connectable(port), "MediaMTX loopback relay did not listen")
        publishers = [
            start(stack, temp, profile[0], publisher(args.ffmpeg, *profile[1:4], uri), stdout=subprocess.DEVNULL)
            for profile, uri in zip(PROFILES, sources)
        ]
        for uri in sources:
            wait_for(lambda: all(p.poll() is None for p in publishers) and describe(port, uri) == 200,
                     "synthetic H.264 publisher did not become ready")
        helper = start(stack, temp, "uri-probe",
                       [args.java, "-cp", args.classpath,
                        "io.github.lunasaw.devicesimulator.onvif.PairedOnvifRtspUriProbe", str(port)],
                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        ready, _, _ = select.select([helper.stdout], [], [], 8)
        require(bool(ready), "ONVIF helper did not emit GetStreamUri results")
        fields = helper.stdout.readline().rstrip("\n").split("\t")
        require(fields == ["ONVIF_RTSP_URIS", *sources], "SOAP returned incorrect or out-of-scope Media1 URIs")

        result = {}
        for profile, uri in zip(PROFILES, fields[1:]):
            name, width, height, _, dominant = profile
            result[name] = decode(args.ffmpeg, args.ffprobe, uri, width, height, dominant)

        out, _ = helper.communicate(input="release\n", timeout=8)
        require(helper.returncode == 0 and out.strip() == "ONVIF_RTSP_RELEASED", "ONVIF route/listener cleanup failed")
        for process in publishers:
            stop(process)
        for uri in sources:
            wait_for(lambda: describe(port, uri) == 404, "RTSP source remained readable after publisher stop")
        stop(relay)
        require(not connectable(port), "loopback RTSP listener survived relay stop")
    result["released"] = {"cameraSoapAndDiscovery": True, "bothPublishers": True, "relay": True}
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mediamtx-archive", type=Path, required=True)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--ffmpeg", default="/usr/bin/ffmpeg")
    parser.add_argument("--ffprobe", default="/usr/bin/ffprobe")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="paired-onvif-media-") as workspace:
        temp = Path(workspace)
        try:
            print(json.dumps(smoke(args, temp), sort_keys=True))
        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
            diagnostics = {p.stem: p.read_text(errors="replace")[-1600:] for p in temp.glob("*.log") if p.stat().st_size}
            raise SystemExit(f"{error}\n{json.dumps(diagnostics, sort_keys=True)}") from error


if __name__ == "__main__":
    main()
