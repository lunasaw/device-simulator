#!/usr/bin/env python3
"""Run two real SIP and two paired ONVIF devices through the console on loopback."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
from urllib.request import Request, urlopen


def wait(fn, predicate):
    deadline = time.monotonic() + 25
    last = None
    while time.monotonic() < deadline:
        try:
            last = fn()
            if predicate(last):
                return last
        except OSError:
            pass
        time.sleep(.1)
    raise AssertionError(f"Unexpected loopback state: {last}")


def request(port, path, post=False):
    req = Request(f"http://127.0.0.1:{port}{path}", method="POST" if post else "GET")
    with urlopen(req, timeout=2) as response:
        return json.load(response)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--sip-port", type=int, default=19560)
    parser.add_argument("--peer-port", type=int, default=19881)
    parser.add_argument("--console-port", type=int, default=19890)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="paired-mixed-") as tmp:
        root = Path(tmp)
        password = root / "password"
        password.write_text(secrets.token_urlsafe(24))
        password.chmod(0o600)
        java = [args.java, "-Xmx128m", "-cp", args.classpath]
        env = dict(os.environ, DS_GB_LAB_PORT=str(args.sip_port), DS_HTTP_PORT=str(args.console_port),
                   DEVICE_SIMULATOR_SIP_PASSWORD_FILE=str(password), DS_STATE_DIR=str(root / "state"),
                   DS_DEVICE_CAP="4", DS_ONVIF_RTSP_MAIN="rtsp://127.0.0.1:8554/main",
                   DS_ONVIF_RTSP_SUB="rtsp://127.0.0.1:8554/sub", DS_ONVIF_NAMESPACE="pair-check",
                   DS_ONVIF_PAIRED_CAP="2")
        with (root / "peer.log").open("w") as peer_log, (root / "console.log").open("w") as console_log:
            peer = subprocess.Popen(java + ["io.github.lunasaw.devicesimulator.peer.SipLabPeer", str(args.sip_port),
                                    str(args.peer_port), "34020000002000000001", str(password), "15"],
                                    stdout=peer_log, stderr=subprocess.STDOUT)
            console = subprocess.Popen(java + ["io.github.lunasaw.devicesimulator.web.PairedMain"], env=env,
                                       stdout=console_log, stderr=subprocess.STDOUT)
            try:
                def status():
                    return request(args.console_port, "/api/status")

                def evidence():
                    return request(args.peer_port, "/api/evidence")

                wait(status, lambda d: d["state"] == "IDLE")
                wait(evidence, lambda d: d["activeRegistrations"] == 0)
                request(args.console_port, "/api/init?gb=2&onvif=2&rate=20&steady=7", post=True)
                wait(status, lambda d: d["state"] == "READY")
                request(args.console_port, "/api/start", post=True)
                steady = wait(status, lambda d: d["state"] == "STEADY")
                observed = evidence()
                assert (steady["gb"], steady["onvif"], steady["observed"], steady["failed"]) == (2, 2, 4, 0), steady
                assert observed["online"] == observed["registeredUnique"] == observed["heartbeatUnique"] == 2, observed
                # The SIP peer hashes its lexically ordered active identifiers, one newline after each.
                known = hashlib.sha256(b"34020000001320000001\n34020000001320000002\n").hexdigest()
                assert observed["onlineIdsSha256"] == observed["registeredIdsSha256"] == known, observed
                destroyed = wait(status, lambda d: d["state"] == "DESTROYED")
                ended = wait(evidence, lambda d: d["online"] == 0 and d["unregisteredUnique"] == 2)
                assert destroyed["allocated"] == destroyed["failed"] == destroyed["remoteUnconfirmed"] == 0, destroyed
                assert destroyed["released"] == 4 and destroyed["verdict"] == "UNVERIFIED", destroyed
                assert ended["expired"] == ended["activeRegistrations"] == 0 and ended["heartbeatAccepted"] >= 4, ended
                print(json.dumps(dict(steadyObserved=steady["observed"], released=destroyed["released"],
                                      sipRegistered=observed["registeredUnique"], sipUnregistered=ended["unregisteredUnique"],
                                      sipOnlineAfter=ended["online"], sipHeartbeats=ended["heartbeatAccepted"],
                                      coordinatorVerdict=destroyed["verdict"], externalMixedCheck="PASS"), sort_keys=True))
            finally:
                for proc in (console, peer):
                    if proc.poll() is None:
                        proc.terminate()
                        try:
                            proc.wait(timeout=8)
                        except subprocess.TimeoutExpired:
                            proc.kill()
                            proc.wait()


if __name__ == "__main__":
    main()
