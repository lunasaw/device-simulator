#!/usr/bin/env python3
"""Validate live runner output against the device track, independent of recorded status."""
from collections import Counter
from pathlib import Path
import sys
import yaml

ROOT = Path(__file__).resolve().parents[1]
EXPECTED = Counter(CORE=14, GB=98, ONVIF=64, MEDIA=28)
RUNNERS = {
    "CoreContracts": ("CORE-",),
    "GbRegistrationContracts": ("GB-REG-",),
    "GbDialogContracts": ("GB-REG-006", "GB-LIVE-", "GB-TALK-", "GB-PLAYBACK-"),
    "GbControlContracts": ("GB-CATALOG-", "GB-QUERY-", "GB-PTZ-", "GB-GPS-", "GB-CONFIG-", "GB-EVENT-"),
    "GbAlarmHistoryMock": ("GB-EVENT-010",),
    "OnvifContracts": ("ONVIF-",),
    "MediaContracts": ("MEDIA-",),
}


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def report(directory):
    source = yaml.safe_load((ROOT / "docs/capabilities/capabilities.yaml").read_text(encoding="utf-8"))
    devices = [c for g in source["groups"] for c in g["capabilities"] if c.get("track", "设备") == "设备"]
    ids = {c["id"] for c in devices}
    require(len(devices) == len(ids) == 204, "device source duplicated or incomplete")
    require(Counter(i.split("-")[0] for i in ids) == EXPECTED, "unexpected protocol counts")
    found = {}
    for runner, prefixes in RUNNERS.items():
        count = 0
        for line in (directory / (runner + ".log")).read_text(encoding="utf-8").splitlines():
            if not line.startswith("PASS"):
                continue
            result, key, observation = line.split("\t")
            require(result == "PASS" and observation.strip(), f"invalid result for {key}")
            require(key in ids and key.startswith(prefixes), f"{runner} unexpected device ID {key}")
            require(key not in found, f"duplicate result for {key}")
            found[key] = "\t".join((key, "TC-" + key, runner, result, observation))
            count += 1
        require(count, f"no results from {runner}")
    require(ids == set(found), f"missing results {sorted(ids - found.keys())}")
    rows = ["id\tcase\trunner\tresult\tobservation"] + [found[i] for i in sorted(ids)]
    output = directory / "devices.tsv"
    output.write_text("\n".join(rows) + "\n", encoding="utf-8")
    print("Device Mock", *[f"{k}={v}" for k, v in EXPECTED.items()],
          f"passed={len(found)} failed=0 skipped=0 duplicates=0")


if __name__ == "__main__":
    report(Path(sys.argv[1]))
