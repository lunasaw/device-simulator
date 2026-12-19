#!/usr/bin/env python3
"""Launch one private candidate and exercise ONVIF via the HTTP and SOAP boundaries only."""
import argparse
import hashlib
import http.client
import json
import os
import secrets
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode, urlsplit

ROOT = Path(__file__).resolve().parents[1]
SOAP = ROOT / "scripts/ds-soap.py"


def check(valid, reason):
    if not valid:
        raise AssertionError(reason)


def now():
    return datetime.now(timezone.utc).isoformat()


def java():
    if "JAVA_HOME" in os.environ:
        return str(Path(os.environ["JAVA_HOME"]) / "bin/java")
    brew = Path("/opt/homebrew/opt/openjdk@17/bin/java")
    return str(brew) if brew.exists() else "java"


def closed(endpoint, shared=False):
    origin = urlsplit(endpoint)
    check(origin.hostname == "127.0.0.1", "unexpected device host")
    conn = http.client.HTTPConnection(origin.hostname, origin.port, timeout=2)
    try:
        conn.request("POST", origin.path, b"")
        check(shared and conn.getresponse().status == 404, "retired endpoint still reachable")
    except ConnectionRefusedError:
        check(not shared, "shared transport stopped too early")
    finally:
        conn.close()


class Candidate:
    def __init__(self, home, args):
        self.args = args
        self.home = home
        self.instance = home / "instance.properties"
        self.secret = home / "password"
        self.proc = None
        self.control = None
        self.management = []
        self.cases = []
        self.finished = []
        self.devices = {}

    def boot(self):
        self.secret.write_text(secrets.token_hex(24))
        self.secret.chmod(0o600)
        archive = self.home / "managed"
        archive.mkdir(mode=0o700)
        cfg = self.home / "sim.properties"
        lines = [
            f"stateDir={self.home}/state",
            "onvif.camera.channel=C1",
            "onvif.restricted.channel=C2",
            "onvif.indexed.channel=C1", "onvif.indexed.clip=red",
            "device.D8.archive.C1.red=1796083200000,red,60000,time",
            "device.D8.archive.C1.blue=1796083320000,blue,60000,time",
            "onvif.missing.clip=missing",
            "onvif.managed.replay=rtsp://127.0.0.1:65520/archive",
            f"onvif.managed.recordingDirectory={archive}",
            "onvif.readonly.replay=rtsp://127.0.0.1:65521/archive",
        ]
        for name in ("indexed", "managed"):
            lines += [f"onvif.{name}.user=fixture", f"onvif.{name}.passwordFile={self.secret}"]
        if self.args.paired:
            namespace = secrets.token_hex(12)
            for name in ("camera", "indexed"):
                lines += [f"onvif.{name}.namespace={namespace}", f"onvif.{name}.shared=true"]
        cfg.write_text("\n".join(lines) + "\n")
        self.proc = subprocess.Popen([java(), "-jar", str(self.args.jar.resolve()), "run",
                                     "--instance", str(self.instance), "--config", str(cfg)],
                                    cwd=self.home, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                    stderr=subprocess.DEVNULL)
        until = time.monotonic() + 20
        while not self.instance.exists():
            check(self.proc.poll() is None, "candidate failed to launch")
            check(time.monotonic() < until, "candidate startup timed out")
            time.sleep(0.05)
        self.control = dict(row.split("=", 1) for row in self.instance.read_text().splitlines()
                            if row and not row.startswith("#"))
        check(int(self.control["pid"]) == self.proc.pid, "instance ownership")
        result = self.api("status")
        check(not result["devices"], "expected a fresh private instance")

    def api(self, path, expected=200, **params):
        read = path in ("status", "metrics")
        url = "/sim/v1/" + path
        if read:
            url += "?" + urlencode(params) if params else ""
        conn = http.client.HTTPConnection("127.0.0.1", int(self.control["port"]), timeout=15)
        item = {"operation": path, "expected": expected}
        self.management.append(item)
        try:
            conn.request("GET" if read else "POST", url, None if read else json.dumps(params).encode(),
                         {"X-DS-Token": self.control["token"], "Content-Type": "application/json"})
            response = conn.getresponse()
            item["actual"] = response.status
            body = response.read(1 << 20)
            check(self.secret.read_bytes() not in body and self.control["token"].encode() not in body, "credential leak")
            check(response.status == expected, f"{path} HTTP {response.status}, expected {expected}")
            result = json.loads(body)
            check(result["ok"] == (expected < 300), path + " business result")
            if expected < 300:
                check(result["runId"] == self.control["runId"], "instance mismatch")
            return result
        finally:
            conn.close()

    def status(self, device):
        found = self.api("status", deviceId=device)["devices"]
        check(len(found) == 1 and found[0]["deviceId"] == device, "device isolation")
        return found[0]

    def create(self, device, target):
        self.api("devices", deviceId=device, model="IPC-" + device, onvifTarget=target)
        saved = self.status(device)
        check(saved["state"] == "stopped" and saved["onvifTarget"] == target, "target readback")

    def start(self, device):
        self.api("lifecycle", deviceId=device, action="start")
        row = self.status(device)
        state = row["onvif"]
        check(row["state"] == "running" and state["ready"] and state["channelId"] == "C1", "ONVIF not ready")
        check(state["requests"] == 0 and state["lastSoapAt"] is None and state["subscriptions"] is None,
              "startup probes counted as external data")
        check(state["wireSerial"] and state["epr"].startswith("urn:uuid:"), "missing wire identity")
        check(state["model"] == "IPC-" + device and state["soap"], "incorrect online model")
        self.devices[device] = state
        return state

    def stop(self, device, shared=False):
        self.api("lifecycle", deviceId=device, action="stop")
        row = self.status(device)
        check(row["state"] == "stopped" and not row["onvif"]["ready"] and
              row["onvif"]["subscriptions"] == 0, "listener not released")
        if device in self.devices:
            closed(self.devices.pop(device)["soap"], shared)

    def remove(self, device):
        self.api("delete", deviceId=device)
        self.api("status", 404, deviceId=device)

    def exercise(self, device, *options):
        state = self.devices[device]
        before = self.status(device)["onvif"]
        args = [sys.executable, str(SOAP), state["soap"], "--details",
                "--model", state["model"], "--serial", state["wireSerial"], *options]
        if state["authenticated"]:
            args += ["--user", "fixture", "--password-file", str(self.secret)]
        proc = subprocess.run(args, capture_output=True, text=True, timeout=40)
        check(proc.stdout, "no SOAP report")
        result = json.loads(proc.stdout)
        self.cases.append({"device": device, **result})
        check(proc.returncode == 0, f"{device} SOAP group failed")
        current = self.status(device)["onvif"]
        check(current["requests"] - before["requests"] == len(result["steps"]), "SOAP request total")
        errors = sum(item["actual"] != 200 for item in result["steps"])
        check(current["failures"] - before["failures"] == errors and
              current["requests"] == current["successes"] + current["failures"], "SOAP failure total")
        check(current["lastSoapAt"] and current["lastOperation"] == result["steps"][-1]["op"], "SOAP telemetry")

    def peers(self):
        self.api("devices", 422, deviceId="D7", onvifTarget="unknown")
        self.api("status", 404, deviceId="D7")
        self.create("D7", "camera")
        self.create("D8", "indexed")
        a, b = self.start("D7"), self.start("D8")
        check(a["wireSerial"] != b["wireSerial"] and a["epr"] != b["epr"] and a["soap"] != b["soap"],
              "identity collision")
        check((urlsplit(a["soap"]).port == urlsplit(b["soap"]).port) == self.args.paired, "unexpected port sharing")
        check(not a["replay"] and not a["search"] and b["search"] and b["clip"] == "red", "replay capabilities")
        check(self.api("metrics")["metrics"]["onvifReady"] == 2, "readiness count")
        check(not a["authenticated"] and b["authenticated"], "authentication config")

    def controls(self):
        self.exercise("D7")
        check(self.status("D8")["onvif"]["requests"] == 0, "request count crossed cameras")
        self.api("sources", 422, deviceId="D7", channelId="C1", role="main", ref="hevc")
        check(self.status("D7")["channels"][0]["main"] == "synthetic", "invalid codec change applied")

    def gaps(self):
        self.exercise("D7", "--sdk-gaps")

    def index(self):
        clips = self.api("recordings", deviceId="D8", channelId="C1", startMs=1796083200000, endMs=1796083260000)
        check([c["id"] for c in clips["recordings"]] == ["red"], "clip identity")
        gap = self.api("recordings", deviceId="D8", channelId="C1", startMs=1796083260000, endMs=1796083320000)
        check(not gap["recordings"], "unexpected recording in gap")
        self.exercise("D8", "--archive", "--interval", "2026-12-01T00:00:00Z", "2026-12-01T00:01:00Z")

    def recovery(self):
        before = self.devices["D7"]
        peer = self.devices["D8"]
        self.stop("D7", self.args.paired)
        check(self.status("D8")["onvif"]["soap"] == peer["soap"], "peer restarted")
        self.exercise("D8", "--archive")
        after = self.start("D7")
        check(self.status("D7")["epoch"] == 2, "boot fence")
        check((after["wireSerial"] == before["wireSerial"]) == self.args.paired and
              (after["epr"] == before["epr"]) == self.args.paired, "SDK identity policy")
        self.exercise("D7")
        self.stop("D7", self.args.paired)
        self.stop("D8")
        self.remove("D7")
        self.remove("D8")

    def unindexed(self):
        self.create("D9", "readonly")
        state = self.start("D9")
        check(state["replay"] and not state["search"], "unexpected Search service")
        self.exercise("D9", "--replay", "rtsp://127.0.0.1:65521/archive")
        self.stop("D9")
        self.remove("D9")

    def missing(self):
        self.create("D10", "missing")
        self.api("lifecycle", 409, deviceId="D10", action="start")
        failed = self.status("D10")
        check(failed["state"] == "stopped" and failed["error"] and not failed["onvif"], "missing clip accepted")
        self.remove("D10")

    def selected_channel(self):
        self.api("devices", 400, deviceId="N1", onvifTarget="restricted")
        self.api("devices", deviceId="N1", kind="NVR", onvifTarget="restricted",
                 channels=[{"channelId": "C1"}, {"channelId": "C2"}])
        self.api("lifecycle", deviceId="N1", action="start")
        state = self.status("N1")["onvif"]
        check(state["ready"] and state["channelId"] == "C2", "wrong channel mapping")
        self.devices["N1"] = state
        self.exercise("N1")
        self.stop("N1")
        self.remove("N1")

    def recording(self):
        self.create("D11", "managed")
        state = self.start("D11")
        check(state["managedRecording"] and state["search"], "job unavailable")
        self.exercise("D11", "--managed", "--replay", "rtsp://127.0.0.1:65520/archive")
        self.stop("D11")
        self.api("lifecycle", 409, deviceId="D11", action="start")
        check(self.status("D11")["state"] == "stopped", "completed archive overwritten")
        self.remove("D11")
        check(not self.api("status")["devices"], "residual devices")

    def shutdown(self):
        try:
            if self.control:
                result = self.api("shutdown", runId=self.control["runId"])
                check(result["metrics"]["unreleased"] == 0, "local resources remain")
                check(self.proc.wait(timeout=15) == 0 and not self.instance.exists(), "shutdown incomplete")
        finally:
            if self.proc and self.proc.poll() is None:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=8)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    self.proc.wait(timeout=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / "target/device-simulator-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--report", type=Path)
    parser.add_argument("--paired", action="store_true", help="explicitly require the paired PR4 candidate")
    args = parser.parse_args()
    report = {"started": now(), "sha256": hashlib.sha256(args.jar.read_bytes()).hexdigest(), "paired": args.paired}
    failures = []
    with tempfile.TemporaryDirectory(prefix="ds-onvif-") as folder:
        runner = Candidate(Path(folder), args)
        steps = (runner.boot, runner.peers, runner.controls, runner.gaps, runner.index, runner.recovery,
                 runner.unindexed, runner.missing, runner.selected_channel, runner.recording)
        try:
            for step in steps:
                step()
                runner.finished.append(step.__name__)
        except Exception as error:
            failures.append({"step": step.__name__, "cause": str(error) if isinstance(error, AssertionError)
                             else type(error).__name__})
        finally:
            try:
                runner.shutdown()
            except Exception as error:
                failures.append({"step": "shutdown", "cause": type(error).__name__})
        report.update(finished=now(), completed=runner.finished, failures=failures,
                      unexecuted=len(steps) - len(runner.finished) - sum(f["step"] != "shutdown" for f in failures),
                      soapGroups=sum(len(s.get("passed", [])) for s in runner.cases),
                      soapRequests=sum(len(s["steps"]) for s in runner.cases if "diagnostic" not in s),
                      diagnostics=sum(len(s["steps"]) for s in runner.cases if "diagnostic" in s),
                      managementRequests=len(runner.management))
    print(json.dumps(report, ensure_ascii=False))
    if args.report:
        args.report.write_text(json.dumps({**report, "management": runner.management, "soap": runner.cases},
                                          ensure_ascii=False, indent=2) + "\n")
    return int(bool(failures))


if __name__ == "__main__":
    raise SystemExit(main())
