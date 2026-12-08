#!/usr/bin/env python3
"""Use only local, authorized simulator and independent lab peer; fails closed on missing evidence."""
import argparse
import json
from pathlib import Path
import time
from sip_shard_evidence import plan, aggregate, assert_exact
from urllib.request import Request, urlopen

p = argparse.ArgumentParser()
p.add_argument("--count", type=int, default=20_000)
p.add_argument("--steady", type=int, default=1_800)
p.add_argument("--rate", type=int, default=500)
p.add_argument("--cycles", type=int, default=3)
p.add_argument("--sample", type=float, default=5)
p.add_argument("--console-port", type=int, default=18090)
p.add_argument("--peer-port", type=int, action="append")
p.add_argument("--sim-pid", type=int, required=True)
p.add_argument("--peer-pid", type=int, action="append", required=True)
p.add_argument("--out", type=Path, required=True)
a = p.parse_args()
assert 1 <= a.count <= 50000 and 1 <= a.cycles <= 10
assert 1 <= a.rate <= 1000 and 1 <= a.steady <= 7100 and 0.1 <= a.sample <= 10
ports = a.peer_port or [18081]
assert len(ports) == len(a.peer_pid) and 1 <= len(ports) <= 8
assert all(1024 <= port <= 65535 for port in ports)
assert len(set(a.peer_pid + [a.sim_pid])) == len(ports) + 1
checks = plan(a.count, len(ports))

def json_at(port, path, post=False):
    req = Request(f"http://127.0.0.1:{port}{path}", method="POST" if post else "GET")
    with urlopen(req, timeout=5) as res:
        return json.load(res)

def status():
    return json_at(a.console_port, "/api/status")

def evidence():
    return aggregate(lambda port: json_at(port, "/api/evidence"), ports)

def proc(pid):
    process = Path(f"/proc/{pid}")
    stats = (process / "status").read_text()
    return dict(fds=len(list((process / "fd").iterdir())),
                **{line.split(":")[0]: int(line.split()[1]) for line in stats.splitlines()
                   if line.startswith(("Threads:", "VmRSS:", "VmHWM:"))})

a.out.parent.mkdir(parents=True, exist_ok=True)
with a.out.open("x") as out:
    def emit(label, **data):
        data.update(label=label, epoch=time.time(), sim=proc(a.sim_pid), peers=[proc(pid) for pid in a.peer_pid])
        out.write(json.dumps(data, ensure_ascii=False) + "\n")
        out.flush()

    def wait_state(states, timeout):
        until = time.monotonic() + timeout
        while time.monotonic() < until:
            s = status()
            if s["state"] in states:
                return s
            if s["state"] in ("FAILED", "DESTROYED"):
                raise AssertionError(s)
            time.sleep(.1)
        raise TimeoutError(status())

    try:
        assert evidence()["online"] == 0, "peer not isolated or not clean"
        emit("idle")
        for cycle in range(1, a.cycles + 1):
            hold = a.steady if cycle == 1 else min(a.steady, 10)
            # Allow a trailing sample despite worker/observer scheduling differences.
            configured_hold = hold + max(2, int(a.sample) + 1)
            begin = time.monotonic()
            json_at(a.console_port, f"/api/init?gb={a.count}&onvif=0&rate={a.rate}&steady={configured_hold}", True)
            s = wait_state({"READY"}, 30)
            assert s["initialized"] == a.count and evidence()["online"] == 0, s
            emit("ready", cycle=cycle, durationMs=round((time.monotonic()-begin)*1000), status=s)
            prior = evidence()
            json_at(a.console_port, "/api/start", True)
            s = wait_state({"STEADY"}, a.count/a.rate+30)
            first = time.monotonic()
            target = first
            while True:
                ev = evidence()
                s = status()
                assert s["state"] == "STEADY" and s["failed"] == 0, s
                assert_exact(checks, ev)
                emit("steady",cycle=cycle,status=s,evidence=ev)
                if time.monotonic()-first >= hold:
                    break
                target += a.sample
                time.sleep(max(0,target-time.monotonic()))
            assert ev["registerAccepted"] - prior["registerAccepted"] >= a.count, ev
            if ev["heartbeatAccepted"] <= prior["heartbeatAccepted"] and hold >= 5:
                raise AssertionError("peer has no new heartbeats")
            json_at(a.console_port, "/api/stop", True)
            s=wait_state({"DESTROYED"},max(120,a.count/a.rate+15))
            ev=evidence()
            assert s["allocated"] == s["inFlight"] == s["remoteUnconfirmed"] == 0, s
            assert s["released"] == a.count and s["localCleanup"] == "COMPLETE", s
            assert all(peer["online"] == peer["activeRegistrations"] == 0 for peer in ev["shards"]), ev
            assert all(after["unregisterAccepted"] - before["unregisterAccepted"] >= sizing[0]
                       for sizing,before,after in zip(checks,prior["shards"],ev["shards"])), ev
            emit("destroyed",cycle=cycle,status=s,evidence=ev)
        emit("pass_lifecycle_only", scope="excludes browser interaction, 100-device perturbation, post-GC heap and Docker")
    finally:
        state=status()["state"]
        if state in ("INITIALIZING","READY","RAMPING","STEADY"):
            json_at(a.console_port,"/api/stop",True)
        if state in ("INITIALIZING","READY","RAMPING","STEADY","DRAINING","DESTROYING"):
            end=time.monotonic()+max(125, a.count/a.rate+20)
            while time.monotonic()<end:
                snapshot=status()
                if snapshot["state"] in ("DESTROYED","FAILED"):
                    emit("finally_cleanup",status=snapshot,evidence=evidence())
                    break
                time.sleep(.25)
            else:
                emit("cleanup_deadline_exceeded",status=status(),evidence=evidence())
