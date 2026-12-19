#!/usr/bin/env python3
"""Validate live runner output against the device track, independent of recorded status."""
from collections import Counter
from pathlib import Path
import hashlib
import os
import re
import sys
from xml.etree import ElementTree
from zipfile import ZipFile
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


def sdk_report(candidate, dependencies):
    """Check both the executable's runtime classpath and the mock test classpath."""
    pom = ElementTree.parse(ROOT / "pom.xml")
    versions = {sdk: pom.findtext(f"{{*}}properties/{{*}}{sdk}.version") for sdk in ("sip", "onvif")}
    require(all(re.fullmatch(r"\d+\.\d+\.\d+", v) for v in versions.values()), "release versions required")
    resolved = [Path(p) for p in dependencies.read_text().strip().split(os.pathsep)]
    with ZipFile(candidate) as jar:
        paths = set(jar.namelist())
        require(not any(p.startswith(("io/github/lunasaw/onvif/", "io/github/lunasaw/gb28181/"))
                        for p in paths), "SDK classes bundled into simulator")
        for name in ("ExtendedStartup", "SharedCamera", "SharedControls", "SharedRecordings", "PairedStartup"):
            require(f"io/github/lunasaw/devicesimulator/onvif/{name}.class" in paths, f"missing {name}")
        manifest = jar.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "")
        classpath = next(line for line in manifest.splitlines() if line.startswith("Class-Path: ")).split()[1:]
    # Include uncommitted candidate changes in the identity of each run.
    source = hashlib.sha256()
    for entry in sorted([ROOT / "pom.xml", *(ROOT / "src").rglob("*"), *(ROOT / "scripts").rglob("*")]):
        if not entry.is_file() or entry.name == ".DS_Store" or "__pycache__" in entry.parts:
            continue
        source.update(entry.relative_to(ROOT).as_posix().encode() + b"\0")
        source.update(hashlib.sha256(entry.read_bytes()).digest())
    print("Maven inputs sha256=" + source.hexdigest())
    print("SDK", *(f"{k}={v}" for k, v in versions.items()))
    print(hashlib.sha256(candidate.read_bytes()).hexdigest(), candidate.name)
    for sdk, names in (("sip", ("sip-common", "gb28181-common", "gb28181-client", "gb28181-server")),
                       ("onvif", ("onvif-client", "onvif-server"))):
        for artifact in names:
            version = versions[sdk]
            filename = f"{artifact}-{version}.jar"
            runtime = candidate.parent / "lib" / filename
            matches = [p for p in resolved if p.name.startswith(artifact + "-")]
            require(len(matches) == 1 and matches[0].name == filename and f"lib/{filename}" in classpath,
                    f"missing or conflicting SDK in classpath: {filename}")
            require(matches[0].read_bytes() == runtime.read_bytes(), f"SDK contents differ: {filename}")
            with ZipFile(runtime) as jar:
                props = jar.read(f"META-INF/maven/io.github.lunasaw/{artifact}/pom.properties").decode()
                require(f"version={version}" in props.splitlines(), f"SDK version mismatch: {filename}")
            print(hashlib.sha256(runtime.read_bytes()).hexdigest(), filename)


if __name__ == "__main__":
    if sys.argv[1] == "--sdk":
        sdk_report(Path(sys.argv[2]), Path(sys.argv[3]))
    else:
        report(Path(sys.argv[1]))
