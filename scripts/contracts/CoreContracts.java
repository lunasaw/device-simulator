package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.media.*;
import io.github.lunasaw.devicesimulator.web.CoreWeb;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;

public final class CoreContracts {
    static void check(boolean c,String detail) { if(!c) throw new AssertionError(detail); }
    static void pass(String id,String msg) { System.out.println("PASS\tCORE-"+id+"\t"+msg); }
    static void reject(int code,Runnable call) {
        try { call.run(); throw new AssertionError("expected failure "+code); }
        catch(Problem ex) { check(ex.status==code,"status "+ex.status+" "+ex.getMessage()); }
    }

    private static final class Store implements Devices.SnapshotStore {
        byte[] saved;
        boolean fail;
        public ObjectNode load() throws IOException { return saved==null?null:JSON.readValue(saved,ObjectNode.class); }
        public void save(ObjectNode next) throws IOException {
            if(fail) throw new IOException("storage unavailable");
            saved=JSON.writeValueAsBytes(next);
        }
    }
    private static final class Peer implements Binding {
        final DevicePort port;
        final boolean isGb;
        final Queue<String> events=new ConcurrentLinkedQueue<>();
        volatile boolean open=true,registered=true,paused,unconfirmed,rejected;
        Peer(DevicePort port,boolean gb) { this.port=port;isGb=gb; }
        public ObjectNode snapshot() {
            if(!isGb) return obj().put("ready",open).put("requests",0);
            return obj().put("state",rejected?"rejected":registered?"online":"offline")
                    .put("registered",registered && !rejected).put("heartbeatFresh",registered && !paused)
                    .put("remoteUnconfirmed",unconfirmed?1:0).put("timeouts",paused?1:0);
        }
        public void register() { registered=true; }
        public void unregister() { registered=false; }
        public void changed(String kind,String channel) { events.add(kind+"/"+channel); }
        public void pauseHeartbeat(boolean value) { paused=value; }
        public void close() { registered=false;open=false; }
        public void powerLoss() { unconfirmed=true;close(); }
    }
    private static final class Lab extends VirtualDevice.Adapters {
        final Map<String,Peer> gb=new ConcurrentHashMap<>(),soap=new ConcurrentHashMap<>();
        final Store store=new Store();
        final Properties props=new Properties();
        volatile Runnable onStart=()->{};
        Lab(boolean initial) {
            props.setProperty("gb.lab.port","5310");
            props.setProperty("onvif.lab.channel","C1");
            if(initial) {
                props.setProperty("devices","D7");
                props.setProperty("device.D7.kind","NVR");
                props.setProperty("device.D7.name","东门");
                props.setProperty("device.D7.gbId","34020000001320000007");
                props.setProperty("device.D7.gbTarget","lab");
                props.setProperty("device.D7.onvifTarget","lab");
                props.setProperty("device.D7.channels","C1,C2");
                for(int i=1;i<=2;i++) {
                    props.setProperty("device.D7.C"+i+".name","入口");
                    props.setProperty("device.D7.C"+i+".gbId","3402000000131000000"+i);
                }
            }
        }
        DeviceManager open() throws IOException {
            return new DeviceManager(new Devices(props,Path.of("target","unused"),false,store),this);
        }
        DeviceMedia media(Path path,Properties config,Set<String> channels) { return MediaFixture.create(config); }
        Binding gb(DevicePort port,Properties config,String target) {
            check(target.equals("lab") && config.getProperty("gb.lab.port").equals("5310"),"wrong registrar");
            var peer=new Peer(port,true);
            gb.put(port.snapshot().path("deviceId").asText(),peer);
            onStart.run();
            return peer;
        }
        Binding onvif(DevicePort port,Properties config,String target) {
            var peer=new Peer(port,false);
            soap.put(port.snapshot().path("deviceId").asText(),peer);
            return peer;
        }
        Peer gb() { return gb.get("D7"); }
        Peer camera() { return soap.get("D7"); }
    }
    private static ObjectNode d() { return obj().put("deviceId","D7"); }
    private static ObjectNode ch() { return d().put("channelId","C1"); }
    private static JsonNode one(ObjectNode response) {
        var devices=response.required("devices");
        check(devices.size()==1,"expected one device");
        return devices.get(0);
    }
    private static ObjectNode metrics(DeviceManager m) { return (ObjectNode)m.request("metrics",obj()).required("metrics"); }
    private static void life(DeviceManager m,String action) { m.request("lifecycle",d().put("action",action)); }
    private static DeviceMedia.Session live(DeviceMedia media,String channel,int n) {
        return media.reserve(channel,"main","live","127.0.0.1",30300+n*2,"udp",123400L+n,96,0,0,"sendonly",()->{});
    }

    private static void domain() throws Exception {
        var lab=new Lab(true);
        String oldRun;
        try(var m=lab.open()) {
            oldRun=m.runId;
            reject(409,()->m.request("devices",d()));
            reject(409,()->m.request("devices",obj().put("deviceId","K").put("gbId","34020000001310000002")));
            reject(409,()->m.request("devices",obj().put("deviceId","K").put("serial","D7")));
            check(one(m.request("status",d())).path("name").asText().equals("东门"),"legacy file");
            m.request("configure",d().put("name","西门"));
            lab.store.fail=true;
            reject(500,()->m.request("configure",d().put("name","lost")));
            lab.store.fail=false;
            check(one(m.request("status",d())).path("name").asText().equals("西门"),"write rollback");
            life(m,"start");
            var gb=lab.gb();var camera=lab.camera();
            gb.port.change("C1","guard",obj().put("armed",false));
            var channels=camera.port.snapshot().path("channels");
            check(!channels.get(0).path("armed").asBoolean() && channels.get(1).path("armed").asBoolean(),"duplicate name alias");
            life(m,"unregister");
            check(camera.open && !gb.registered && camera.port.snapshot().path("name").asText().equals("西门"),"protocol shutdown isolation");
            life(m,"restart");
            try { camera.port.change("C1","basic",obj().put("name","stale"));throw new AssertionError("retired write"); }
            catch(IllegalStateException expected) { check(!camera.open && !gb.open,"retired protocols"); }
            check(lab.gb().port.snapshot().path("name").asText().equals("西门"),"stale boot");
            pass("DOMAIN-003","双协议共享通道布防、注销互不影响，重启拒绝上一代回写");
            live(lab.gb().port.media(),"C1",1).start();
            check(metrics(m).path("activeLive").asInt()==1,"session before reboot");
        }
        try(var m=lab.open()) {
            var node=one(m.request("status",d()));
            check(node.path("gbId").asText().equals("34020000001320000007") && node.path("serial").asText().equals("D7")
                && node.at("/channels/1/gbId").asText().equals("34020000001310000002"),"identity drift");
            pass("DOMAIN-001","重复设备号、通道国标号和序列号均拒绝，同名通道独立，重启保留身份");
            check(node.path("name").asText().equals("西门") && node.path("state").asText().equals("stopped")
                && node.path("media").isNull() && metrics(m).path("activeLive").asInt()==0,"snapshot restart");
            pass("DOMAIN-002","导入 properties，模拟持久化失败保留旧值，重新加载快照不继承媒体会话");
            reject(403,()->m.request("shutdown",obj().put("runId",oldRun)));
            life(m,"start");
            check(m.request("shutdown",obj().put("runId",m.runId)).at("/metrics/stopped").asInt()==1,"shutdown");
            reject(409,()->m.request("status",obj()));
        }
    }

    private static void web() throws Exception {
        var lab=new Lab(true);
        try(var m=lab.open();var web=new CoreWeb(m)) {
            Path config=Files.createTempFile("ds-preflight-",".properties");
            try {
                lab.props.setProperty("stateDir",config+".unused");
                try(var out=Files.newOutputStream(config)) { lab.props.store(out,null); }
                check(one(web.cli(0,"check --config "+config)).path("state").asText().equals("stopped"),"preflight");
                check(!Files.exists(Path.of(config+".unused")),"preflight created state");
            } finally { Files.deleteIfExists(config); }
            reject(422,()->m.request("configure",d().put("gbTarget","unknown")));
            check(lab.gb.isEmpty() && lab.soap.isEmpty(),"traffic during validation");
            web.cli(0,"start --device D7");
            var result=web.page("status?deviceId=D7",null,200);
            check(one(result).path("state").asText().equals("running") && result.at("/options/targets/gb/lab/port").asInt()==5310,"page start");
            pass("API-003","无界面预检不落状态，启动与关闭可达，旧 runId 不能关闭新实例");
            pass("API-005","未知目标预检拒绝且无协议活动，CLI 和页面使用相同目标配置");
            web.cli(4,"start --device D7");
            web.page("lifecycle",d().put("action","stop"),200);
            check(one(web.cli(0,"status --device D7")).path("state").asText().equals("stopped"),"CLI stop readback");
            pass("API-001","CLI 发起启动、页面读取并停机、CLI 再查，重复启动返回冲突");
            web.cli(0,"start --device D7");
            web.cli(0,"wait --for onvif-ready --timeout 1s");
            lab.gb().rejected=true;
            web.cli(4,"wait --for gb-registered --timeout 1s");
            lab.gb().rejected=false;
            web.cli(5,"wait --for sending --timeout 40ms");
            lab.gb().unconfirmed=true;
            web.cli(6,"stop --device D7");
            web.cli(0,"delete --device D7");
            web.cli(2,"wait --for stopped --timeout 1s");
            pass("API-004","就绪、拒绝、超时、未确认、空选退出码分别为 0、4、5、6、2，标准输出单行可解析");
        }
    }
    private static void actions() throws Exception {
        var lab=new Lab(true);
        try(var m=lab.open()) {
            life(m,"start");
            m.request("faults",d().put("type","heartbeat"));
            var state=m.request("metrics",obj());
            var summary=state.required("metrics");
            check(summary.path("registered").asInt()==1 && summary.path("heartbeatFresh").asInt()==0
                    && summary.path("onvifReady").asInt()==1 && summary.path("requests").asInt()==0
                    && summary.path("timeouts").isNull() && summary.path("gbTimeouts").asInt()==1
                    && summary.path("subscriptions").isNull() && one(state).path("anomaly").asBoolean(),"separate readiness");
            m.request("faults",d().put("type","heartbeat").put("clear",true));
            check(metrics(m).path("heartbeatFresh").asInt()==1,"heartbeat resume");
            pass("API-006","在一次采样中区分注册、心跳过期、ONVIF 就绪和零请求，缺测值为 null");
            var media=lab.gb().port.media();
            var lease=live(media,"C1",1);
            check(metrics(m).path("packets").asInt()==0,"traffic before start");
            lease.start();
            GbDialogMedia.sample(media,()->{
                var stats=m.request("metrics",d().put("sessionId",lease.id())).required("metrics");
                check(stats.path("packets").asInt()==3 && stats.path("bytesSent").asInt()==2749
                    && stats.path("kbps").asInt()==21 && stats.path("receiverPackets").isNull(),"sender statistics");
            });
            check(metrics(m).path("kbps").asInt()==0 && metrics(m).path("activeLive").asInt()==0,"rate after stop");
            pass("API-007","预留无包，发包窗口按会话核对字节、包数与速率，停止清零，接收端计数独立");
            lab.camera().port.change("C1","ptz",obj().put("action","absolute").put("pan",0.25).put("tilt",-0.5));
            check(lab.gb().port.ptz("C1").path("pan").asDouble()==0.25,"shared pose");
            var alarm=ch().put("type","motion").put("state","active");
            m.request("alarms",alarm);m.request("alarms",alarm);
            check(Collections.frequency(lab.gb().events,"alarm:motion/C1")==1 &&
                Collections.frequency(lab.camera().events,"alarm/C1")==1 && metrics(m).path("activeAlarms").asInt()==1,"alarm fanout");
            media.record("C1",true);
            check(metrics(m).path("recording").asInt()==1,"recording state");
            media.record("C1",false);
            GbDialogMedia.flush(media);
            check(metrics(m).path("recording").asInt()==0,"recording stop");
            try(var talk=media.reserve("C1","main","talk","127.0.0.1",30080,"udp",551,8,0,0,"recvonly",()->{})) {
                var s=m.request("metrics",d().put("sessionId",talk.id()));
                check(s.at("/metrics/activeTalk").asInt()==1 && one(s).at("/media/sessions/0/direction").asText().equals("recvonly"),"talk direction");
            }
            pass("API-008","跨协议读回云台，重复告警去重并分别通知，检查录制状态和音频方向");
            var first=live(media,"C1",2);var other=live(media,"C2",3);
            first.start();other.start();
            m.request("channels",ch().put("state","off"));
            check(!first.active() && other.active(),"sibling channel stopped");
            try { live(media,"C1",4);throw new AssertionError("offline accepted"); } catch(IllegalStateException expected) {}
            m.request("channels",ch().put("state","on"));
            var next=live(media,"C1",4);next.start();
            var fault=d().put("type","stream-loss").put("sessionId",next.id());
            m.request("faults",fault);
            check(!next.active() && other.active(),"unrelated reader stopped");
            m.request("faults",fault.put("clear",true));
            var replacement=live(media,"C1",5);replacement.start();
            check(replacement.active() && !next.active(),"stream recovery");
            var prior=lab.gb();
            m.request("faults",d().put("type","power-loss"));
            check(!replacement.active() && !other.active() && prior.unconfirmed && !lab.camera().open,"power loss");
            m.request("faults",d().put("type","power-loss").put("clear",true));
            check(prior!=lab.gb() && metrics(m).path("activeLive").asInt()==0 && metrics(m).path("started").asInt()==1,"power recovery");
            pass("FAULT-001","F03 心跳、F04 掉电、F12 通道离线及 F14 单会话断流分别命中、恢复，旧流不复活");
        }
    }
    private static ObjectNode batch(String op) { return obj().put("action",op).put("all",true).put("rate",100).put("concurrency",1); }
    private static ObjectNode create() {
        return obj().put("action","create").put("prefix","U").put("count",6).put("gbCount",4).put("onvifCount",4)
                .put("gbStart","34020000001320000011").put("channelStart","34020000001310000011")
                .put("gbTarget","lab").put("onvifTarget","lab");
    }
    private static void batches() throws Exception {
        var lab=new Lab(false);
        try(var m=lab.open();var other=new Lab(true).open()) {
            life(other,"start");
            m.request("batch",create());
            var pending=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            lab.onStart=()->{
                pending.countDown();
                try { check(release.await(5,TimeUnit.SECONDS),"cancel timed out"); }
                catch(InterruptedException e) { throw new AssertionError(e); }
            };
            var run=CompletableFuture.supplyAsync(()->m.request("batch",batch("start")));
            try {
                check(pending.await(5,TimeUnit.SECONDS),"batch not started");
                var progress=m.request("status",obj()).required("batch");
                check(progress.path("target").asInt()==6 && progress.path("completed").asInt()==0,"progress");
                var cancel=obj().put("action","cancel").put("batchId",progress.required("batchId").asText());
                reject(409,()->other.request("batch",cancel));
                check(m.request("batch",cancel).at("/cancellation/cancelled").asBoolean(),"cancel signal");
            } finally { release.countDown(); }
            var cancelled=run.get(5,TimeUnit.SECONDS);
            check(!cancelled.path("ok").asBoolean() && cancelled.at("/metrics/started").asInt()==1
                    && cancelled.at("/results/1/deviceId").asText().equals("U2") && cancelled.at("/results/1/reason").asText().equals("cancelled")
                    && metrics(other).path("started").asInt()==1,"partial result");
            lab.gb.get("U1").unconfirmed=true;
            check(m.request("batch",batch("stop")).at("/metrics/remoteUnconfirmed").asInt()==1,"unknown confirmation");
            lab.onStart=()->{};
            var ids=new TreeSet<String>();
            for(int iteration=0;iteration<2;iteration++) {
                var started=m.request("batch",batch("start"));
                var current=new TreeSet<String>();
                for(var node:started.required("devices")) if(node.has("gbTarget")) {
                    check(node.at("/gb/registered").asBoolean() && current.add(node.required("gbId").asText()),"duplicate or offline");
                }
                if(iteration==0) ids.addAll(current);
                check(started.path("ok").asBoolean() && ids.equals(current) && current.size()==4
                    && started.at("/metrics/target").asInt()==6 && started.at("/metrics/registered").asInt()==4
                    && started.at("/metrics/onvifReady").asInt()==4 && started.at("/metrics/started").asInt()==6
                    && m.request("status",obj().put("protocol","onvif")).path("devices").size()==4,"mixed counts");
                var a=lab.gb.get("U1").port.media();var b=lab.soap.get("U3").port.media();
                live(a,"C1",1).start();live(b,"C1",2).start();
                check(metrics(m).path("activeLive").asInt()==2,"concurrent readers");
                GbDialogMedia.frames(a,MediaFixture.last(a),6,6,false,500);
                check(metrics(m).path("activeLive").asInt()==1,"premature sibling cleanup");
                GbDialogMedia.frames(b,MediaFixture.last(b),6,6,false,500);
                var end=m.request("batch",batch("stop"));
                check(end.at("/metrics/stopped").asInt()==6 && end.at("/metrics/registered").asInt()==0
                    && end.at("/metrics/activeLive").asInt()==0 && end.at("/metrics/unreleased").asInt()==0
                    && lab.gb.values().stream().noneMatch(x->x.open) && lab.soap.values().stream().noneMatch(x->x.open),"batch drain");
            }
            pass("API-009","暂停一个批次读取进度，按批次号取消，检查失败行、协议筛选、双协议去重、跨实例隔离与未确认数");
            pass("LOAD-001","两次启动同一组六台逻辑设备，按四个国标身份核对在线集合，停机后绑定清零");
            pass("LOAD-003","六台中各四个国标和 ONVIF 绑定，两路并存分别收取六帧，逐路回收");
        }
    }
    public static void main(String[] args) throws Exception {
        domain();
        web();
        actions();
        batches();
    }
}
