#!/usr/bin/env python3
"""Interface-only regression. Run a private JAR + loopback registrar. Never drive an existing process."""
import argparse
import concurrent.futures
import re
import contextlib
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
import urllib.parse

ROOT = Path(__file__).resolve().parent.parent
JAVA = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
JAR = ROOT / "target/device-simulator-0.1.0-SNAPSHOT.jar"
CP = f"{JAR}{os.pathsep}{JAR.parent}/lib/*"
PROJECT = 6629203
ENVIRONMENT = 51195170


def require(ok, description):
    if not ok:
        raise AssertionError(description)


def available(kind=socket.SOCK_STREAM):
    with socket.socket(type=kind) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def terminate(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(18)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(5)


@contextlib.contextmanager
def lab(home, server="34020000002000000001"):
    secret = home / "gb.pass"
    secret.write_text(secrets.token_hex(16))
    secret.chmod(0o600)
    port, observe = available(socket.SOCK_DGRAM), available()
    with open(home / "lab.log", "ab") as log:
        proc = subprocess.Popen([JAVA, "-cp", CP, "io.github.lunasaw.devicesimulator.peer.SipLabPeer",
                                 str(port), str(observe), server, str(secret), "15"],
                                stdout=log, stderr=log)
        try:
            for _ in range(150):
                require(proc.poll() is None, "isolated peer failed")
                try:
                    with socket.create_connection(("127.0.0.1", observe), .3):
                        break
                except OSError:
                    time.sleep(.1)
            else:
                raise TimeoutError("peer startup")
            yield port, secret
        finally:
            terminate(proc)


class Candidate:
    def __init__(self, root, peer, report, *, fixed=False, extra=""):
        self.root = root
        self.report = report
        self.file = root / "instance"
        self.config = root / "device.properties"
        self.root.mkdir(mode=0o700, exist_ok=True)
        self.config.write_text(f"""controlPort={19761 if fixed else 0}
gb.lab.port={peer[0]}
gb.lab.passwordFile={peer[1]}
onvif.local.httpPort={19762 if fixed else 0}
onvif.archive.httpPort={19762 if fixed else 0}
onvif.archive.clip=A
route.test=0,179,0;5,-179,1
archive.C1.A=1796083200000,red,120000,time
archive.C1.B=1796083320000,blue,120000,time
{extra}
""")

    def __enter__(self):
        require(not self.file.exists(), "stale instance file")
        with open(self.root / "service.log", "ab") as out:
            self.proc = subprocess.Popen([JAVA, "-jar", str(JAR), "run", "--config", str(self.config),
                                          "--instance", str(self.file)], stdout=out, stderr=out)
        try:
            for _ in range(300):
                require(self.proc.poll() is None, "candidate startup failed")
                if self.file.exists():
                    p = dict(line.split("=", 1) for line in self.file.read_text().splitlines() if "=" in line)
                    require(int(p['pid']) == self.proc.pid, "instance ownership")
                    self.token, self.run_id, self.port = p["token"], p["runId"], int(p["port"])
                    self.report["instances"].append(self.run_id)
                    return self
                time.sleep(.05)
            raise TimeoutError("candidate startup")
        except BaseException:
            terminate(self.proc)
            raise

    def __exit__(self, typ, error, tb):
        outcome = {"runId": self.run_id, "released": False}
        self.report["cleanup"].append(outcome)
        try:
            if self.proc.poll() is None and self.file.exists():
                data = self.call("shutdown", runId=self.run_id)
                require(not data["metrics"]["unreleased"], "local residual")
                outcome["remoteUnconfirmed"] = data["metrics"]["remoteUnconfirmed"]
            require(self.proc.wait(18) == 0 and not self.file.exists(), "shutdown")
            outcome["released"] = True
        except Exception as cleanup:
            outcome["error"] = type(cleanup).__name__
            if typ is None:
                raise
        finally:
            terminate(self.proc)

    def call(self, path, expect=200, *, credential=None, headers=None, method=None, raw=None, **data):
        method = method or ("GET" if path in ("status", "metrics", "snapshot") else "POST")
        hdr = {"Content-Type": "application/json", "X-DS-Token": credential if credential is not None else self.token}
        hdr.update(headers or {})
        url = "/sim/v1/" + path
        body = raw if raw is not None else json.dumps(data).encode()
        if method == "GET":
            url += "?" + urllib.parse.urlencode(data) if data else ""
            body = None
        row = dict(index=len(self.report["requests"])+1, path=path, expected=expect)
        self.report["requests"].append(row)
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        try:
            conn.request(method, url, body, hdr)
            response = conn.getresponse()
            row["actual"] = response.status
            if path=="snapshot" and expect==200:
                require(response.status==200 and response.getheader("Content-Type")=="image/jpeg","snapshot type")
                require(len(response.read())>100,"empty snapshot")
                row["passed"]=True
                return
            reply = json.loads(response.read())
            require(response.status == expect and reply["ok"] == (expect == 200),
                    f"{row} reason={reply.get('reason')}")
            require(reply["runId"] == self.run_id and reply["version"] == 1, "instance correlation")
            require(self.token not in str(reply), "token leak")
            if expect != 200:
                require(reply["reason"], "missing rejection reason")
            row["passed"] = True
            return reply
        finally:
            conn.close()

    def wait(self, device, predicate, timeout=10):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            d = self.call("status", deviceId=device)["devices"][0]
            if predicate(d):
                return d
            time.sleep(.3)
        raise TimeoutError(f"{device} last GB state {d['gb']['state']}")


def exercise(root, peer, result):
    completed = result["groups"]
    cfg = dict(deviceId="A")
    ch = dict(**cfg, channelId="C1")
    with Candidate(root / "a", peer, result) as a, Candidate(root / "b", peer, result) as b:
        q = a.call
        def status():
            return q("status", **cfg)["devices"][0]
        def power(action, code=200):
            return q("lifecycle", code, **cfg, action=action)
        def channel():
            return status()["channels"][0]

        q("status", 403, credential=b.token)
        q("shutdown", 403, runId=b.run_id)
        q("status", 403, headers={"Origin": "https://example.invalid"})
        q("metrics", 403, credential="")
        q("metrics", 405, method="POST")
        q("status", 400, unexpected=1)
        q("status", 404, deviceId="missing")
        q("status", 404, protocol="gb")
        q("metrics", 400, protocol="other")
        q("devices", 400, raw=b"[")
        q("devices", 400, raw=b" " * 65537)
        q("devices", 400, headers={"Content-Type":"text/plain"}, **cfg)
        for path in ("devices","configure","delete","lifecycle","channels","sources","position",
                     "alarms","faults","batch","recordings","shutdown"):
            q(path,400)
            q(path,403,credential="wrong")
            if path not in ("devices","batch","shutdown"):
                q(path,404,deviceId="absent")
        completed.append("authorization-validation")
        for bad in ("", "a.b", "../", "x"*49, 1, None):
            q("devices",400,deviceId=bad)
        q("devices",422,**cfg,onvifTarget="arbitrary")
        q("devices",400,**cfg,channels=[])
        q("devices",400,**cfg,channels=[dict(channelId="C1",ptzConfig={})])
        q("devices",409,**cfg,kind="NVR",channels=[dict(channelId="X")]*2)
        require(q("status")["devices"]==[], "failed create side effect")
        q("devices",**cfg,kind="NVR",channels=[dict(channelId="C1"),dict(channelId="C2")])
        b.call("devices",**cfg)
        q("devices",409,**cfg)
        q("devices",409,deviceId="B",serial="A")
        q("configure",400,**cfg,heartbeatCount=0)
        q("configure",400,**cfg,heartbeatInterval=3601)
        q("configure",400,**cfg,name=" ")
        require(status()["name"]=="A", "failed config changed name")
        store = a.root / "instance.state"
        store.chmod(0o500)
        try:
            q("configure",500,**cfg,name="禁止写入")
            require(status()["name"]=="A","failed persistence exposed")
        finally:
            store.chmod(0o700)
        q("configure",**cfg,name="北门",heartbeatInterval=1,heartbeatCount=30,expiration=60)
        q("channels",409,**ch,state="off")
        power("unknown",400)
        power("start")
        power("start",409)
        power("register",422)
        q("configure",400,**cfg,serial="B")
        q("delete",409,**cfg)
        require(b.call("status",**cfg)["devices"][0]["state"]=="stopped","instance collision")
        completed.append("identity-isolation")
        for path,extra in (("channels",dict(state="on")),("sources",dict(role="main",ref="red")),
                           ("alarms",dict(state="active",type="motion")),("recordings",dict(startMs=0,endMs=1))):
            q(path,404,**cfg,channelId="missing",**extra)
            q(path,400,**ch)
        q("configure",**cfg,channels=[dict(channelId="C1"),dict(channelId="C2"),dict(channelId="yard")])
        q("snapshot",400,**ch)
        q("snapshot",400,**ch,role="extra")
        q("snapshot",**ch,role="sub")
        q("snapshot",404,**cfg,channelId="missing",role="main")
        q("channels",deviceId="A",channelId="yard",state="off")
        q("snapshot",409,**cfg,channelId="yard",role="main")
        q("configure",**cfg,channels=[dict(channelId="C1"),dict(channelId="C2")])
        q("configure",409,**cfg,channels=[dict(channelId="yard")])
        q("channels",400,**ch,state="invalid")
        for state in ("off","off","on"):
            q("channels",**ch,state=state)
            channels=status()["channels"]
            require(channels[0]["online"]==(state=="on") and channels[1]["online"],"channel isolation")
        q("sources",400,**ch,role="third",ref="red")
        q("sources",422,**ch,role="main",ref="missing")
        require(channel()["main"]=="synthetic","bad source side effect")
        for role,ref in (("main","blue"),("sub","hevc")):
            q("sources",**ch,role=role,ref=ref)
            require(channel()[role]==ref,"source readback")
        q("recordings",400,**ch,startMs=-1,endMs=0)
        q("recordings",400,**ch,startMs=1,endMs=1)
        for start,end,ids in ((0,1,["A"]),(60000,180000,["A","B"]),(120000,240000,["B"]),(240000,300000,[])):
            clips=q("recordings",**ch,startMs=1796083200000+start,endMs=1796083200000+end)["recordings"]
            require([v["id"] for v in clips]==ids,"half-open index")
        completed.append("channels-sources-archive")
        q("position",**cfg,latitude=90,longitude=-180)
        q("position",400,**cfg,latitude=90.01,longitude=0)
        q("position",400,**cfg,latitude=0,longitude=-181)
        q("position",422,**cfg,ref="missing")
        require(status()["position"]["latitude"]==90,"position changed on failure")
        q("position",**cfg,ref="test")
        time.sleep(.3)
        point=status()["position"]
        require(point["latitude"]>0 and abs(point["longitude"])>178,"route interpolation")
        q("alarms",400,**ch,type="unsupported",state="active")
        q("alarms",409,**ch,type="motion",state="cleared")
        for event in ("motion","tamper","storage","video-loss"):
            for state in ("active","active","cleared","cleared"):
                q("alarms",**ch,type=event,state=state)
                require(q("metrics",**cfg)["metrics"]["activeAlarms"]==int(state=="active"),"alarm lifecycle")
        q("faults",422,**cfg,type="heartbeat")
        q("faults",404,**cfg,type="stream-loss",sessionId="unknown")
        q("faults",400,**cfg,type="power-loss",durationMs=99)
        q("faults",**cfg,type="power-loss",durationMs=350)
        require(status()["state"]=="stopped","power loss")
        power("stop")
        time.sleep(.5)
        require(status()["state"]=="stopped","stale recovery")
        power("start")
        q("faults",**cfg,type="power-loss",durationMs=100)
        time.sleep(.35)
        require(status()["state"]=="running" and not channel()["alarms"],"automatic recovery")
        completed.append("events-gps-recovery")
        q("batch",400,action="start",deviceIds=[])
        q("batch",400,action="create",prefix="gb",count=129)
        q("batch",400,action="create",prefix="gb",count=2,gbPercent=101)
        q("batch",400,action="start",deviceIds=["A","A"])
        q("batch",409,action="create",prefix="gb",count=2,gbCount=2,gbTarget="lab",
          gbStart="34020000001320000001",channelStart="34020000001320000001")
        require(len(q("status")["devices"])==1,"failed batch left devices")
        q("batch",action="create",prefix="gb",count=2,gbPercent=50,gbTarget="lab",onvifTarget="local",
          gbStart="34020000001320000001",channelStart="34020000001310000001")
        q("configure",deviceId="gb1",heartbeatInterval=1)
        def bulk(action, ids=("gb1","gb2"), code=200):
            return q("batch",code,action=action,deviceIds=list(ids),concurrency=2,rate=5)
        bulk("start")
        a.wait("gb1",lambda d:d["gb"]["registered"] and d["gb"]["heartbeatFresh"])
        measures=q("metrics")["metrics"]
        require(measures["registered"]==1 and measures["onvifReady"]==1 and measures["started"]==3,"mixed totals")
        require(measures["decodedFrames"] is None and measures["receiverPackets"] is None,"missing evidence")
        partial=bulk("stop",("absent","gb2"),409)
        require([r["ok"] for r in partial["results"]]==[False,True],"partial failure")
        a.wait("gb1",lambda d:d["gb"]["registered"])
        outcome=bulk("stop")
        require(not outcome["metrics"]["remoteUnconfirmed"],"logout unconfirmed")
        bulk("delete")
        completed.append("batch-gb-onvif")
        q("batch",action="create",prefix="cancel",count=3)
        names=["cancel1","cancel2","cancel3"]
        q("batch",409,action="cancel",batchId="old")
        with concurrent.futures.ThreadPoolExecutor(1) as pool:
            pending=pool.submit(q,"batch",409,action="start",deviceIds=names,rate=1,concurrency=1)
            end=time.monotonic()+5
            while time.monotonic()<end:
                job=q("status").get("batch")
                if job and job["completed"]==1:
                    q("batch",action="cancel",batchId=job["batchId"])
                    break
                time.sleep(.05)
            rows=pending.result(timeout=8)["results"]
            require([r["ok"] for r in rows]==[True,False,False],"cancellation boundary")
        bulk("stop",names)
        bulk("delete",names)
        completed.append("cancel")
        power("stop")
        b.call("delete",**cfg)
    with Candidate(root / "a", peer, result) as restored:
        require(restored.run_id!=a.run_id,"generation")
        restored.call("status",403,credential=a.token)
        d=restored.call("status",**cfg)["devices"][0]
        require(d["name"]=="北门" and d["state"]=="stopped" and d["channels"][0]["main"]=="blue" and
                d["epoch"]==0 and d["media"] is None,"persisted state")
        restored.call("delete",**cfg)
        restored.call("delete",404,**cfg)
        require(not restored.call("status")["devices"],"cleanup")
    completed.append("restore")
    bundle=root/"legacy.properties"
    secret=peer[1].read_text()
    bundle.write_text(f"host=127.0.0.1\nport={peer[0]}\nserverId=34020000002000000001\n"
                      f"deviceId=34020000001320000009\npassword={secret}\nrevision=1\n")
    with Candidate(root/"legacy",peer,result,extra=f"devices=old\ngb.old.managedFile={bundle}\n"
                   "device.old.gbTarget=old\ndevice.old.C1.gbId=34020000001310000009") as legacy:
        doc=legacy.call("status",deviceId="old")
        require(doc["devices"][0]["gbId"]=="34020000001320000009","managed id")
        require(secret not in str(doc) and secret not in (legacy.root/"instance.state/devices.json").read_text(),"managed secret")
        legacy.call("configure",422,deviceId="old",gbId="34020000001320000008")
        legacy.call("delete",deviceId="old")
    completed.append("managed-import")

    second=root/"second"
    second.mkdir(mode=0o700)
    server="34020000002000000002"
    with lab(second,server) as other, Candidate(root/"fanout",peer,result,
            extra=f"gb.lab.additionalTargets=second\ngb.second.port={other[0]}\n"
                  f"gb.second.serverId={server}\ngb.second.passwordFile={other[1]}") as app:
        app.call("devices",deviceId="multi",gbTarget="lab",gbId="34020000001320000002",
                 channels=[dict(channelId="C1",gbId="34020000001310000002")])
        app.call("lifecycle",deviceId="multi",action="start")
        gb=app.wait("multi",lambda d:d["gb"]["registered"])["gb"]
        require(set(gb["bindings"])=={"lab","second"} and
                len({v["sipPort"] for v in gb["bindings"].values() if v["registered"]})==2,
                "independent registrar states")
        require(app.call("metrics")["metrics"]["registered"]==1,"double counted GB camera")
        end=app.call("lifecycle",deviceId="multi",action="stop")
        require(end["metrics"]["remoteUnconfirmed"]==0,"multi-registrar release")
        app.call("delete",deviceId="multi")
    completed.append("multi-registrar")


def run_apifox(opt, a, report, access):
    """Pipe the short-lived control token directly into the CLI. No secrets in argv or reports."""
    dest=a.root / "reports"
    dest.mkdir()
    args=["run","--project",str(PROJECT),"--branch","main","--test-suite",str(opt.suite),
          "-e",str(ENVIRONMENT),"--env-var","dsToken="+a.token,"--env-var","dsPrefix=run"+secrets.token_hex(4),
          "--timeout-request","25000","--ignore-redirects","--upload-report","overview",
          "--color","off","-r","cli,json","--out-dir",str(dest)]
    require(opt.suite==49691 and a.port==19761,"unexpected suite or port")
    # Use the official Node entry point. Send local arguments through stdin instead of ps-visible flags.

    if access:
        args.extend(["--access-token",access])
    bootstrap='const fs=require("node:fs");process.argv.push(...JSON.parse(fs.readFileSync(0,"utf8")));require(process.argv[1])'
    proc=subprocess.run(["node","-e",bootstrap,str(opt.apifox.resolve())],
                        input=json.dumps(args),text=True,
                        env={k:v for k,v in os.environ.items() if k!="APIFOX_ACCESS_TOKEN"},
                        stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=480)
    out=proc.stdout.replace(a.token,"[redacted]")
    if access:
        out=out.replace(access,"[redacted]")
    report["exitCode"]=proc.returncode
    report["suite"]=opt.suite
    for path in sorted(dest.rglob("*.json")):
        item=json.loads(path.read_text())
        report.setdefault("cliReports",[]).append({"file":path.name,"stats":item.get("run",{}).get("stats"),"keys":list(item)})
    opt.report.parent.mkdir(parents=True,exist_ok=True)
    report["steps"]=re.findall(r"^↳ (DS-[^\n]+)",out,re.M)
    report["groups"]=sorted({step[:6] for step in report["steps"]})
    link=re.search(r"https://app.apifox.com/link/project/6629203/api-test/test-report/[0-9]+",out)
    if link:
        report["url"]=link.group()
    if proc.returncode:
        print("Failed steps",re.findall(r'inside "([^"]+)"',out)[:20])
    print("Apifox exit",proc.returncode,"reports",len(report.get("cliReports",[])))
    require(proc.returncode==0,"Apifox runner failed")
    require(len(report.get("cliReports",[]))==1,"missing CLI report")
    stats=report["cliReports"][0]["stats"]
    for key,total in [("iterations",27),("requests",262),("assertions",524)]:
        require(stats[key]["total"]==total and not stats[key]["failed"] and not stats[key]["pending"],
                "unexpected CLI "+key)
    a.proc.wait(timeout=15)


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--report",type=Path,required=True)
    parser.add_argument("--apifox",type=Path,help="official CLI launcher")
    parser.add_argument("--suite",type=int,default=49691)
    opt=parser.parse_args()
    access=os.environ.pop("APIFOX_ACCESS_TOKEN",None)
    report={"jarSha256":hashlib.sha256(JAR.read_bytes()).hexdigest(),"instances":[],"groups":[],"requests":[],"cleanup":[],"passed":False}
    try:
        with tempfile.TemporaryDirectory(prefix="ds-http-") as folder:
            root=Path(folder)
            with lab(root) as peer:
                if opt.apifox:
                    with Candidate(root/"app",peer,report,fixed=True) as a:
                        run_apifox(opt,a,report,access)
                else:
                    exercise(root,peer,report)
        report["passed"]=True
    finally:
        opt.report.parent.mkdir(exist_ok=True,parents=True)
        opt.report.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")
        print("HTTP",len(report.get("steps",report["requests"])),"groups",len(report["groups"]),"success",report["passed"])


if __name__=="__main__":
    main()
