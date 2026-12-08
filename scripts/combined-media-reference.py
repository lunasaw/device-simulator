#!/usr/bin/env python3
"""Explicit local fixture combiner; isolated harness evidence, never product-image acceptance."""
import argparse
import fcntl
import hashlib
import json
import os
import re
import resource
import signal
import subprocess
import time
from decimal import Decimal
from pathlib import Path

LOCK = "/tmp/device-simulator-media-heavy.lock"
ARCHIVE_SHA = "8143486d886cc2d5c76f98d687cfb2ee6daf947fd45989c9322c0618057dcf5b"
GB_CLASS = "io.github.lunasaw.devicesimulator.gb.media.GbMediaScaleSmoke"
GB_IDS = {f"3402000000132{i:07}" for i in range(1, 17)}
ONVIF_IDS = {f"onvif-{i}" for i in range(1, 17)}
DURATION = Decimal(300)
GB_ROUTE = re.compile(
    r"^GB device=(\d{20}) decoded=(\d+) packets=(\d+) gaps=(\d+) "
    r"maxDecodeGapMs=(\d+) bitrateMbps=([0-9.]+) teardown=PASS$", re.M)


def need(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def number(value):
    d = Decimal(str(value))
    need(d.is_finite(), "non-finite evidence measurement")
    return d


def gb_common(log):
    route_rows = GB_ROUTE.findall(log)
    need(len(route_rows) == 16 and {r[0] for r in route_rows} == GB_IDS, "wrong/duplicate GB routes")
    for dev, frames, packets, gaps, stall, mbps in route_rows:
        need(int(frames) >= 7500 and int(packets) > 0 and int(gaps) == 0 and int(stall) <= 3000
             and Decimal("1.65") <= number(mbps) <= Decimal("2.6"), f"invalid GB metrics: {dev}")
    passes = re.findall(r"^PASS GB FORMAL half: streams=16 commonDecodeSeconds=([0-9.]+) "
                        r"1080p25; released=16$", log, re.M)
    bounds = re.findall(r"^GB common decoder window epochMs=(\d+)\.\.(\d+)$", log, re.M)
    need(len(passes) == len(bounds) == 1, "GB formal proof/teardown marker missing or duplicated")
    start, end = (Decimal(i) / 1000 for i in bounds[0])
    need(end - start >= DURATION and abs((end - start) - number(passes[0])) <= Decimal(".005"),
         "GB decode interval is short or inconsistent")
    return start, end


def onvif_common(evidence):
    need(evidence.get("pass") is True and evidence.get("scope") == "ONVIF-only synthetic capacity",
         "ONVIF formal evidence failed (or only preflight)")
    routes = evidence.get("routes", {})
    need(set(routes) == ONVIF_IDS, "wrong ONVIF routes")
    teardown = evidence.get("teardown", {})
    need(teardown.get("udpAndSoap") == teardown.get("rtsp404") == 16 and teardown.get("relayClosed") is True,
         "incomplete ONVIF teardown")
    for name, route in routes.items():
        need(route.get("codec") == "h264" and route.get("width") == 1920 and route.get("height") == 1080
             and number(route.get("decodedFrames")) >= 7350 and number(route.get("durationSeconds")) >= DURATION
             and Decimal("24.5") <= number(route.get("decodeFps")) <= Decimal("25.5")
             and Decimal(0) <= number(route.get("maxFrameProgressGapSeconds")) <= Decimal(2)
             and Decimal(1700000) <= number(route.get("receivedBitsPerSecond")) <= Decimal(2350000),
             f"invalid ONVIF metrics: {name}")
    start, end = number(evidence["commonStartEpoch"]), number(evidence["commonEndEpoch"])
    need(end - start >= DURATION and abs(end - start - number(evidence["commonSeconds"])) <= Decimal(".005"),
         "ONVIF decode interval is short or inconsistent")
    return start, end


def verify(gb_log, onvif, gb_exit, onvif_exit):
    need(gb_exit == 0 and onvif_exit == 0, "both independently recorded runner exits must be zero")
    gb_start, gb_end = gb_common(gb_log)
    onvif_start, onvif_end = onvif_common(onvif)
    start, end = max(gb_start, onvif_start), min(gb_end, onvif_end)
    need(end - start >= DURATION, f"actual decoded overlap is only {end-start:.3f}s")
    return {"pass": True, "scope": "isolated combined synthetic harnesses, not product-image acceptance",
            "gbRoutes": 16, "onvifRoutes": 16, "gbExit": gb_exit, "onvifExit": onvif_exit,
            "commonStartEpoch": str(start), "commonEndEpoch": str(end),
            "commonDecodeSeconds": str(end - start)}


def read_onvif(path):
    return json.loads(path.read_text(encoding="utf-8"))


def idle_snapshot():
    allowed = os.sched_getaffinity(0)
    names = {f"cpu{cpu}" for cpu in allowed}
    records = [row.split() for row in Path("/proc/stat").read_text(encoding="ascii").splitlines()]
    records = [list(map(int, r[1:9])) for r in records if r and r[0] in names]
    need(len(records) == len(allowed), "cannot measure effective CPU idle counter")
    return sum(map(sum, records)), sum(r[3] + r[4] for r in records)


def source_sha(repo):
    result = subprocess.run(["git", "-C", str(repo), "rev-parse", "HEAD"], check=True, text=True,
                            capture_output=True).stdout.strip()
    need(re.fullmatch(r"[0-9a-f]{40}", result), "unusable evidence source revision")
    return result


def preflight(a):
    # Establish separate, already-completed formal proof on both sides first.
    gb_common(a.passed_gb_log.read_text(encoding="utf-8"))
    onvif_common(read_onvif(a.passed_onvif_json))
    need(os.uname().sysname == "Linux" and os.path.isfile("/usr/bin/ffmpeg"), "Linux and fixed codec required")
    need(len(os.sched_getaffinity(0)) >= 8, "need at least 8 effective CPUs before combined synthetic trial")
    need(resource.getrlimit(resource.RLIMIT_NOFILE)[0] >= 1024, "need >=1024 local FDs")
    free = re.search(r"^MemAvailable:\s+(\d+) kB$", Path("/proc/meminfo").read_text(), re.M)
    need(free and int(free[1]) >= 4 * 1024**2, "need >=4 GiB available RAM")
    t0, i0 = idle_snapshot()
    time.sleep(2)
    t1, i1 = idle_snapshot()
    need(t1 > t0 and (i1-i0)/(t1-t0) >= .75, "host already busy; postpone the combined test")
    with a.archive.open("rb") as archive:
        need(hashlib.file_digest(archive, "sha256").hexdigest() == ARCHIVE_SHA, "wrong pinned local ONVIF relay archive")
    need(a.java.is_file() and os.access(a.java, os.X_OK), "explicit Java binary required")
    runner = a.onvif_checkout / "scripts" / "onvif-capacity" / "run.py"
    need(runner.is_file(), "expected fixed ONVIF verifier entrypoint")
    return runner.resolve()


def terminate(group):
    if group is None or group.poll() is not None:
        return
    os.killpg(group.pid, signal.SIGTERM)
    try:
        group.wait(12)
    except subprocess.TimeoutExpired:
        os.killpg(group.pid, signal.SIGKILL)
        group.wait(3)


def launch(a):
    need(a.approved_isolated_loopback, "explicit reviewed isolated-loopback approval required")
    # Outer lock is held for preflight + the complete pair. Neither direct child command takes it.
    with open(LOCK, "a", encoding="ascii") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        runner = preflight(a)
        revisions = {"gbSourceCommit": source_sha(Path(__file__).resolve().parent.parent),
                     "onvifSourceCommit": source_sha(a.onvif_checkout)}
        a.out.mkdir(parents=True, exist_ok=False)
        gb_path = a.out / "gb.log"
        onvif_output = a.out / "onvif"
        gb = of = None
        try:
            with gb_path.open("w", encoding="utf-8") as gb_log, (a.out/"onvif.log").open("w", encoding="utf-8") as onvif_log:
                start_epoch = int(time.time()) + 165
                gb = subprocess.Popen([str(a.java), "-Xmx512m", "-cp", a.gb_classpath, GB_CLASS,
                                       "--formal", str(start_epoch)], stdout=gb_log, stderr=gb_log,
                                      stdin=subprocess.DEVNULL, start_new_session=True)
                ready = f"GB READY routes=16 coordinatedEpochMs={start_epoch * 1000}"
                while time.time() < start_epoch - 25 and gb.poll() is None:
                    if ready in gb_path.read_text(encoding="utf-8", errors="replace"):
                        break
                    time.sleep(.25)
                else:
                    raise RuntimeError("GB failed to prepare early enough for coordinated decode")
                # ONVIF retains a longer observation window; GB also emits actual (not planned) epoch bounds.
                of = subprocess.Popen(["python3", "-u", str(runner), "--java", str(a.java), "--ffmpeg", "/usr/bin/ffmpeg",
                                       "--archive", str(a.archive.resolve()), "--classpath", a.onvif_classpath,
                                       "--out", str(onvif_output.resolve()), "--duration", "480"],
                                      stdout=onvif_log, stderr=onvif_log, stdin=subprocess.DEVNULL, start_new_session=True)
                limit = time.monotonic() + 600
                while gb.poll() is None or of.poll() is None:
                    need(time.monotonic() < limit, "combined phase exceeded deadline")
                    need(gb.poll() in (None, 0) and of.poll() in (None, 0), "a child exited unsuccessfully")
                    time.sleep(.25)
                result = verify(gb_path.read_text(encoding="utf-8"),
                                read_onvif(onvif_output / "evidence.json"), gb.returncode, of.returncode)
                result.update(revisions)
                (a.out/"combined.json").write_text(json.dumps(result, indent=2)+"\n", encoding="utf-8")
                print(json.dumps(result, indent=2))
        except BaseException as error:
            result = {"pass": False, "reason": str(error), **revisions,
                      "gbExitAtFailure": gb.poll() if gb else None,
                      "onvifExitAtFailure": of.poll() if of else None}
            (a.out/"combined.json").write_text(json.dumps(result, indent=2)+"\n", encoding="utf-8")
            raise
        finally:
            try:
                terminate(gb)
            finally:
                terminate(of)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    cmd = parser.add_subparsers(dest="mode", required=True)
    check = cmd.add_parser("verify", help="check already-captured evidence; starts nothing")
    check.add_argument("gb_log", type=Path)
    check.add_argument("onvif_json", type=Path)
    check.add_argument("--gb-exit", type=int, required=True)
    check.add_argument("--onvif-exit", type=int, required=True)
    run = cmd.add_parser("run", help="explicitly run in an approved isolated synthetic environment")
    run.add_argument("--approved-isolated-loopback", action="store_true")
    for key in ("java", "onvif-checkout", "archive", "out", "passed-gb-log", "passed-onvif-json"):
        run.add_argument("--"+key, type=Path, required=True)
    run.add_argument("--gb-classpath", required=True)
    run.add_argument("--onvif-classpath", required=True)
    args = parser.parse_args()
    if args.mode == "verify":
        result = verify(args.gb_log.read_text(encoding="utf-8"), read_onvif(args.onvif_json), args.gb_exit, args.onvif_exit)
        print(json.dumps(result, indent=2))
    else:
        launch(args)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(KeyboardInterrupt("test terminated")))
    main()
