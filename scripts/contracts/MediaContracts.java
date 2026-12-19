package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import static io.github.lunasaw.devicesimulator.media.MediaFixture.*;

/** One executable contract per device-owned MEDIA capability. All external boundaries are in memory. */
public final class MediaContracts {
    static final long ZERO=Instant.parse("2026-12-01T23:59:59Z").toEpochMilli();
    @FunctionalInterface interface Check { void run() throws Exception; }
    private record Case(Check action,String evidence) {}
    private static final Map<String,Case> cases=new LinkedHashMap<>();
    private static void add(String id,Check action,String evidence) {
        if(cases.put("MEDIA-"+id,new Case(action,evidence))!=null) throw new AssertionError("duplicate capability");
    }
    static {
        add("SOURCE-001",MediaContracts::h264,"检查 H.264 编码参数、两周期访问单元和缺帧拒绝");
        add("SOURCE-002",MediaContracts::shared,"十读者只提交一次编码，提前退出不影响同伴，最后退出取消待编码任务");
        add("SOURCE-003",MediaContracts::loop,"三轮非整块文件游标按时长回绕，检查转码与关键帧重入参数");
        add("SOURCE-004",MediaContracts::sources,"主辅流和第二通道独立选源，错误绑定保留原素材及规格");
        add("SOURCE-005",MediaWireContracts::hevc,"核对 HEVC 选择、PS 映射、FU 重组及编码失败回收");
        add("SOURCE-006",MediaContracts::pose,"云台方向和变焦改变裁切参数，姿态稳定且非法设置不污染配置");
        add("SESSION-001",MediaContracts::lease,"预留至启动前静默，停止释放且旧会话不能再次发送");
        add("SESSION-002",MediaContracts::many,"并行主辅租约端口和 SSRC 独立，冲突与超额拒绝，单路释放无串流");
        add("SESSION-003",MediaContracts::reconnect,"断流记录终止原因，离线拒绝新会话，恢复换源仅新租约可用");
        add("SESSION-004",MediaContracts::backpressure,"模拟阻塞写触发慢读者回收，正常旁路持续发包，满队列可重试");
        add("SESSION-005",MediaContracts::preview,"核对 MP4 活跃租约门控、惰性缓存和退订隔离，快照离线及编码异常拒绝");
        add("RTP-001",MediaWireContracts::timestamps,"解析 PS 的 SCR 和 PTS，验证跨二十秒边界及三十三位回绕连续");
        add("RTP-002",MediaWireContracts::fragments,"逐包核对 SSRC、序号和时戳，按 PES 长度重组并检查数据与缺包");
        add("RTP-003",()->MediaWireContracts.tcp("active"),"主动连接适配器只走拨号，校验 RFC4571 连续帧与超长拒绝");
        add("RTP-004",()->MediaWireContracts.tcp("passive"),"被动连接适配器只走接收，拒绝异源并核对分帧及回收");
        add("RTP-005",MediaWireContracts::feedback,"解析 SR 时间和计数，RR 回绕、重排、异源和停机后反馈不串流");
        add("ARCHIVE-001",MediaArchiveContracts::query,"跨日、半开边界、空洞和分页快照集合一致，重复或重叠片段拒绝");
        add("ARCHIVE-002",MediaArchiveContracts::record,"模拟写入、封存发布和失败，未封口不可查，失败不发布半片");
        add("ARCHIVE-003",MediaArchiveContracts::overwrite,"配额耗尽保护在读和预置片，释放后重试按最早自有片回收");
        add("ARCHIVE-004",MediaArchiveContracts::fixture,"预生成计划绑定 UTC、颜色和机位，拒绝越界帧和无效片名");
        add("ARCHIVE-005",MediaArchiveContracts::controls,"虚拟时钟核对暂停冻结、跳转第二片、倍速间隔与非法操作不改状态");
        add("ARCHIVE-006",MediaArchiveContracts::download,"按下载窗口核对首尾包、时长与单次 EOF，提前关闭不触发完成回调");
        add("RTSP-001",MediaRtspContracts::publish,"内存 DESCRIBE、SETUP、PLAY 核对主辅规格及会话隔离，停一路不影响另一路");
        add("RTSP-002",MediaRtspContracts::pull,"内存拉流检查授权轨道、断流重建、跨源和错误编码拒绝");
        add("RTSP-003",MediaRtspContracts::replay,"双回放租约时间窗独立，立即定位、时戳、CSeq 和越界拒绝");
        add("AUDIO-001",MediaWireContracts::tone,"从 A 律样本测算音调频率、脉冲节律和周期回绕");
        add("AUDIO-002",MediaWireContracts::duplex,"双向 PCMA 各自时钟、解码及乱序丢包统计，单向限制和停止隔离");
        add("AUDIO-003",MediaWireContracts::sync,"比对视频标记与音频脉冲的虚拟时钟偏差、累计漂移及同一 PS 内 PTS");
    }

    public static void verify(String id) throws Exception {
        var item=cases.get(id);
        if(item==null) throw new AssertionError("unknown contract "+id);
        try { item.action.run(); }
        catch(Exception | AssertionError e) { throw new AssertionError(id+" failed",e); }
    }

    public static void main(String[] args) throws Exception {
        if(args.length!=0) throw new AssertionError("run the complete MEDIA suite");
        for(var item:cases.entrySet()) {
            verify(item.getKey());
            System.out.println("PASS\t"+item.getKey()+"\t"+item.getValue().evidence);
        }
    }

    static void check(boolean valid,String message) {
        if(!valid) throw new AssertionError(message);
    }
    static void reject(Class<? extends Exception> expected,Check command) {
        try { command.run(); }
        catch(Exception e) {
            if(expected.isInstance(e)) return;
            throw new AssertionError("unexpected failure",e);
        }
        throw new AssertionError("expected "+expected.getSimpleName());
    }
    static DeviceMedia device() { return device(new Properties()); }
    static DeviceMedia device(Properties config) {
        config.setProperty("archive.C1.A",ZERO+",red,1000,time");
        config.setProperty("archive.C1.B",(ZERO+1000)+",blue,1000,time");
        config.setProperty("archive.C1.C",(ZERO+3000)+",green,1000,alarm");
        config.setProperty("archive.C2.A",ZERO+",blue,1000,time");
        var media=create(config);
        media.source("C1","main","synthetic");
        media.source("C1","sub","blue");
        media.source("C2","main","green");
        return media;
    }
    static DeviceMedia.Session live(DeviceMedia media,String channel,String role,long ssrc) {
        return media.reserve(channel,role,"live","127.0.0.1",24000,"udp",ssrc,96,0,0,"sendonly",null);
    }
    static DeviceMedia.Session history(DeviceMedia media,String kind,long ssrc,long from,long to,Runnable eof) {
        return media.reserve("C1","main",kind,"127.0.0.1",24000,"udp",ssrc,96,ZERO+from,ZERO+to,"sendonly",eof);
    }
    static Video.Block block(DeviceMedia m,String channel,String role,long frame) {
        return new Video.Block(m.source(channel,role),channel,role,m.pose(channel),ZERO,frame,true,null);
    }

    static final class Codec implements Video.Runner {
        List<String> args;
        int omit;
        @Override public byte[] run(List<String> args,Video.Pipe pipe,int timeout) {
            this.args=List.copyOf(args);
            int count=Integer.parseInt(option("-frames:v"));
            var bytes=new ByteArrayOutputStream();
            for(int i=0;i<count-omit;i++) bytes.writeBytes(access(option("-c:v").equals("libx265"),i));
            return bytes.toByteArray();
        }
        String option(String key) {
            int i=args.indexOf(key);
            check(i>=0 && i+1<args.size(),"missing codec flag "+key);
            return args.get(i+1);
        }
    }

    private static void h264() {
        try(var m=device()) {
            Codec c=new Codec();
            var first=block(m,"C1","main",0);
            var encoded=first.encode(c);
            check(c.option("-c:v").equals("libx264") && c.option("-profile:v").equals("main")
                    && c.option("-g").equals("15") && c.option("-bf").equals("0"),"H264 flags");
            check(encoded.size()==first.window() && !Arrays.equals(encoded.get(0),encoded.get(1)),"missing access unit");
            var next=block(m,"C1","main",first.window());
            check(next.frame()*1000/next.fps()==2000 && next.encode(c).size()==encoded.size(),"block cadence");
            check(Video.units(encoded.get(0)).stream().anyMatch(u->(u[0]&31)==5),"IDR");
            c.omit=1;
            reject(IllegalStateException.class,()->first.encode(c));
        }
    }
    private static void shared() throws Exception {
        try(var m=device()) {
            var b=block(m,"C1","main",0);
            var pending=new ArrayDeque<Runnable>();
            var called=new AtomicInteger();
            var readers=new ArrayList<Video.Read>();
            for(int i=0;i<10;i++) readers.add(new Video.Read(b,pending::add,k->{
                called.incrementAndGet();
                return k.encode(new Codec());
            },false));
            check(pending.size()==1,"duplicate encoders");
            readers.get(0).close();
            pending.remove().run();
            var data=readers.get(1).get(50);
            for(int i=1;i<10;i++) {
                check(data==readers.get(i).get(50),"reader did not share immutable block");
                readers.get(i).close();
            }
            var cancelled=new Video.Read(b,pending::add,k->{ called.incrementAndGet();return data; },false);
            cancelled.close();
            pending.remove().run();
            check(called.get()==1 && pending.isEmpty(),"last close did not cancel encoder");
            reject(java.util.concurrent.CancellationException.class,()->cancelled.get(50));
        }
    }
    private static void loop() {
        try(var m=device()) {
            var src=new Video.Source("movie",Path.of("mock.mkv"),500,0,2500,null,false);
            var s=new Stream(m,"C1","main","live",src,0,0,1,96,"sendonly",null,
                    io(m).gb("127.0.0.1",24000,"udp"),false,false);
            try {
                for(int n=0;n<=75;n++) {
                    var frame=s.frame(n);
                    check(frame.block().frame()+frame.index()==n%25 && frame.contentMs()==n*100L,"loop cursor");
                }
                var c=new Codec();
                s.frame(24).block().encode(c);
                check(c.option("-stream_loop").equals("-1") && c.option("-ss").equals("2.0")
                        && c.option("-g").equals("1") && c.option("-c:v").equals("libx264"),"file normalization");
                s.frame(25).block().encode(c);
                check(c.option("-ss").equals("0.0"),"did not return to first keyframe");
                reject(IllegalArgumentException.class,()->m.source("C1","main","unregistered"));
            } finally { s.finish("stopped"); }
        }
    }
    private static void sources() {
        try(var m=device()) {
            var main=block(m,"C1","main",0);
            var sub=block(m,"C1","sub",0);
            var peer=block(m,"C2","main",0);
            check(main.width()==640 && main.height()==360 && main.fps()==15 && sub.width()==320
                    && sub.height()==180 && sub.fps()==10,"profile geometry");
            check(sub.source().ref().equals("blue") && peer.source().ref().equals("green")
                    && !main.channel().equals(peer.channel()),"profile isolation");
            reject(IllegalArgumentException.class,()->m.source("C1","sub","bad/ref"));
            check(m.source("C1","sub").equals(sub.source()),"failed change discarded source");
        }
    }
    private static void pose() {
        try(var m=device()) {
            var c=new Codec();
            block(m,"C1","main",0).encode(c);
            String original=c.option("-vf");
            m.pose("C1",1,-1,.5);
            block(m,"C1","main",20).encode(c);
            var fields=c.option("-vf").split(",");
            var crop=fields[0].split(":");
            check(!original.equals(c.option("-vf")) && Math.abs(Double.parseDouble(crop[0].split("\\*")[1])-.6)<1e-9
                    && crop[2].endsWith("*1.0") && crop[3].endsWith("*1.0"),"crop displacement");
            reject(IllegalArgumentException.class,()->m.pose("C1",0,0,1.01));
            block(m,"C1","main",40).encode(c);
            check(c.option("-vf").startsWith(fields[0]+",") && m.pose("C2").equals(Video.Pose.HOME),"unstable crop");
        }
    }
    private static void lease() {
        try(var m=device()) {
            var s=live(m,"C1","main",1);
            var out=io(m).output(s.id());
            check(!out.started && out.packets.isEmpty() && last(m).snapshot().path("status").asText().equals("reserved"),"pre-ACK send");
            out.sent=x->{ if(x.packets.size()==3) s.close(); };
            s.start();s.start();
            check(io(m).tasks.size()==1,"duplicate worker");
            io(m).runNext();
            check(out.packets.size()==3 && out.closed && !s.active(),"post-stop transmission");
            reject(IllegalStateException.class,s::start);
            try(var newer=live(m,"C1","main",1)) {
                s.close();
                check(newer.active() && !newer.id().equals(s.id()) && m.snapshot().path("released").asInt()==1,"stale release");
            }
        }
    }
    private static void many() {
        var props=new Properties();props.setProperty("media.maxSessions","2");
        try(var m=device(props)) {
            var a=live(m,"C1","main",1);
            reject(IllegalStateException.class,()->live(m,"C2","main",1));
            check(io(m).outputs.get(1).closed,"rejected output leaked");
            var b=live(m,"C1","sub",2);
            reject(IllegalStateException.class,()->live(m,"C2","main",3));
            a.start();b.start();
            check(a.localPort()!=b.localPort() && m.snapshot().path("activeSessions").asInt()==2,"port collision");
            a.close();
            check(b.active() && !io(m).output(b.id()).closed,"peer closed");
            reject(IllegalStateException.class,()->m.settings("C1",JsonNodeFactory.instance.objectNode(),true,
                    ()->{throw new AssertionError("committed active encoder");}));
            b.close();
            check(m.snapshot().path("activeSessions").asInt()==0,"active readers remain");
        }
    }
    private static void reconnect() {
        try(var m=device()) {
            var first=live(m,"C1","main",1);
            first.start();m.interrupt(first.id());
            check(!first.active() && last(m).snapshot().path("reason").asText().equals("stream-loss"),"lost stream not reported");
            m.offline("C1");
            reject(IllegalStateException.class,()->live(m,"C1","main",2));
            m.source("C1","main","red");m.online("C1");
            try(var next=live(m,"C1","main",1)) {
                next.start();
                reject(IllegalArgumentException.class,()->m.interrupt(first.id()));
                check(next.active() && stream(m,next.id()).frame(0).block().source().ref().equals("red"),"replacement unavailable");
            }
        }
    }
    private static void backpressure() throws Exception {
        try(var m=device()) {
            var first=live(m,"C1","main",1);
            var peer=history(m,"playback",2,0,200,null);
            io(m).output(first.id()).sent=x->{ io(m).time+=2_100_000_000L;stream(m,first.id()).watch(); };
            first.start();peer.start();
            io(m).runNext();
            check(!first.active() && peer.active() && stream(m,first.id()).snapshot().path("reason").asText().equals("slow-reader"),
                    "watchdog did not isolate slow output");
            io(m).runNext();
            check(io(m).output(peer.id()).packets.size()==6 && !peer.active(),"healthy peer stalled");
            var b=block(m,"C2","main",0);
            reject(RejectedExecutionException.class,()->new Video.Read(b,r->{throw new RejectedExecutionException();},k->List.of(),false));
            try(var retry=io(m).read(b)) { check(retry.get(50).size()==b.window(),"busy queue retained failed job"); }
        }
    }
    private static void preview() {
        try(var m=device();var live=live(m,"C1","main",1)) {
            live.start();
            var gate=new io.github.lunasaw.devicesimulator.gb.media.LocalPsFixtureProvider.Preview();
            AtomicInteger remux=new AtomicInteger();
            java.util.function.Function<List<String>,byte[]> encode=command->{
                check(command.contains("mp4") && command.contains("+frag_keyframe+empty_moov+default_base_moof")
                        && command.contains("setts=pts=N*9000:dts=N*9000"),"fragmented MP4 configuration");
                remux.incrementAndGet();
                return new byte[]{1,2,3,4};
            };
            check(gate.read(()->false,encode).length==0 && remux.get()==0,"inactive preview");
            byte[] shown=gate.read(live::active,encode);
            shown[0]=0;
            check(gate.read(live::active,encode)[0]==1 && remux.get()==1 && live.active(),"preview cache or lease changed");
            var jpg=m.jpeg("C1","sub");
            check(jpg.length>0 && io(m).preview.length>jpg.length && live.active(),"preview interfered with live");
            io(m).failEncode=true;
            reject(IllegalStateException.class,()->m.jpeg("C2","main"));
            m.offline("C1");
            reject(IllegalStateException.class,()->m.jpeg("C1","sub"));
            check(!live.active() && gate.read(live::active,encode).length==0,"cached preview after retirement");
        }
    }
}
