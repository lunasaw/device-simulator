"""GC comparison for a separate isolated diagnostic run, never for timed steady."""
import json
import os
from pathlib import Path
import stat
import time
import uuid

def _stat(pid, entry):
    proc = Path(f"/proc/{pid}")
    if proc.stat().st_uid != os.getuid() and os.getuid() != 0:
        raise ValueError("not an owned lab process")
    cmd = (proc / "cmdline").read_bytes().split(b"\x00")
    if entry.encode() not in cmd or (proc / "comm").read_text().strip() != "java":
        raise ValueError("not the expected Java lab process")
    # Linux stat's second field is parenthesized and may itself contain spaces.
    start = (proc / "stat").read_text().rpartition(") ")[2].split()[19]
    fields = {row.split(":")[0]: int(row.split()[1]) for row in (proc / "status").read_text().splitlines()
              if row.startswith(("Threads:", "VmRSS:", "VmHWM:"))}
    return start, dict(fields, fds=len(list((proc / "fd").iterdir())))

def attach_targets(sim, peers, ports):
    labels = [("sim", sim, "io.github.lunasaw.devicesimulator.web.Main")]
    labels.extend((f"peer-{port}",pid,"io.github.lunasaw.devicesimulator.peer.SipLabPeer") for pid,port in zip(peers,ports))
    return [(label,pid,entry,_stat(pid,entry)[0]) for label,pid,entry in labels]

def record(directory, cycle, targets, channel):
    box=Path(channel)
    assert stat.S_IMODE(box.lstat().st_mode)==0o700 and not box.is_symlink(), "private diagnostic channel required"
    result = {"cycle": cycle, "processes": {}}
    for label,pid,entry,start in targets:
        if _stat(pid,entry)[0] != start:
            raise ValueError("lab PID reused")
        nonce=uuid.uuid4().hex
        response=box/f"{label}-{nonce}.json"
        tmp=box/f"{label}-{nonce}.tmp"
        with tmp.open("x") as f:
            f.write(nonce+"\n")
        tmp.rename(box/f"{label}.request")
        until=time.monotonic()+15
        while not response.exists() and time.monotonic()<until:
            time.sleep(.1)
        if not response.is_file() or response.is_symlink():
            raise TimeoutError(f"no post-GC sample from {label}")
        sample=json.loads(response.read_text())
        response.unlink()
        assert sample.pop("nonce")==nonce and sample.pop("pid")==pid
        assert sample["gcAfter"]>sample["gcBefore"]>=0, (label,"no confirmed GC")
        start_after, fields = _stat(pid,entry)
        if start_after != start:
            raise ValueError("lab process changed while sampling")
        result["processes"][label] = dict(fields,**sample)
    out = Path(directory) / f"cycle-{cycle:02}.json"
    with out.open("x") as f:
        json.dump(result,f,indent=2,sort_keys=True)

def check_summary(directory, cycles):
    rows = [json.loads((Path(directory) / f"cycle-{i:02}.json").read_text())["processes"]
            for i in range(1, cycles+1)]
    base = rows[0]
    for count,row in enumerate(rows[1:],2):
        for label, old in base.items():
            fresh=row[label]
            assert fresh["fds"]-old["fds"] <= 2, (count,label,"FD growth",old,fresh)
            assert fresh["Threads"]-old["Threads"] <= 2, (count,label,"thread growth",old,fresh)
            assert fresh["heapLiveKiB"]-old["heapLiveKiB"] <= max(16384,old["heapLiveKiB"]*0.10), (
                count,label,"GC live heap growth",old,fresh)
