package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.devicesimulator.media.MediaFixture;
import io.github.lunasaw.devicesimulator.media.MediaFixture.Reservation;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.sip.SipFactory;
import javax.sip.header.*;
import javax.sip.message.*;
import static io.github.lunasaw.devicesimulator.gb.GbRegistrationContracts.*;
import static io.github.lunasaw.devicesimulator.media.GbDialogMedia.*;
import static org.mockito.Mockito.*;

/** Mock the network and codec, retaining SIP parsing, transactions, dialog state and Stream. */
public final class GbDialogContracts {
    private static final String CHANNEL="34020000001310000007", SERVER="34020000002000000001";
    private static final long BASE=Instant.parse("2026-12-18T23:59:00Z").getEpochSecond();
    private static final String MAIN="0123401001", SUB="0123401002", PAST="1123401001";
    private static void pass(String id,String behavior) { System.out.println("PASS\tGB-"+id+"\t"+behavior); }
    private static Properties settings() {
        var p=properties();
        for(int i=0;i<6;i++) p.setProperty("archive.C1.segment"+i, (BASE+i*30)*1000+",red,30000,time");
        p.setProperty("gb.lab.pairAudio","true");
        return p;
    }
    private static String sdp(String name,String ssrc,String extra) {
        boolean past=name.equals("Download")||name.equals("Playback"), audio=name.equals("Talk")||name.equals("Audio");
        return "v=0\r\no="+SERVER+" 0 0 IN IP4 127.0.0.1\r\ns="+(name.equals("Audio")?"Play":name)+"\r\n"
            +(past?"u="+CHANNEL+":0\r\n":"")+"c=IN IP4 127.0.0.1\r\nt="+(past?BASE+" "+(BASE+125):"0 0")+"\r\nm="
            +(audio?"audio":"video")+" 30000 "+(extra.contains("setup:")?"TCP/":"")+"RTP/AVP "+(audio?"8":"96")+"\r\n"
            +(extra.contains("send")?"":"a=recvonly\r\n")+"a=rtpmap:"+(audio?"8 PCMA/8000":"96 PS/90000")+"\r\n"+extra+"y="+ssrc+"\r\n";
    }

    private static final class Rig extends Peer {
        final DeviceMedia media;
        final GbService service;
        final Queue<Runnable> actions=new ArrayDeque<>(), leases=new ArrayDeque<>();
        int serial;
        Rig() throws Exception {
            super(settings());
            online();
            var info=GbXml.object().put("gbId",D7).put("deviceId","D7");
            info.putArray("channels").addObject().put("gbId",CHANNEL).put("channelId","C1").put("name","东门").put("online",true);
            var device=mock(DevicePort.class);
            media=MediaFixture.create(settings());
            media.source("C1","main","synthetic");
            media.source("C1","sub","green");
            when(device.media()).thenReturn(media);
            when(device.snapshot()).thenAnswer(i->info.deepCopy());
            var queue=mock(ScheduledThreadPoolExecutor.class);
            when(queue.getQueue()).thenReturn(new LinkedBlockingQueue<>());
            doAnswer(i->{actions.add(i.getArgument(0));return null;}).when(queue).execute(any());
            service=new GbService(device,config,engine,new SingleGbMonitor(),D7,new GbPlan(device,config.zone),queue,leases::add);
            engine.route(service);
        }
        void drain() {
            int remaining=200;
            while (!actions.isEmpty()) {
                check(--remaining>0,"unbounded submit");
                actions.remove().run();
            }
        }
        void allocate() { leases.remove().run(); drain(); }
        void receive(Request r) throws Exception { feed(r,COMMAND); drain(); }
        Response expect(int code) {
            Message result=sent.poll();
            check(result instanceof Response r && r.getStatusCode()==code,
                "expected "+code+" received "+(result instanceof Response r?r.getStatusCode():"no response"));
            return (Response)result;
        }
        void pendingNone() { check(sent.isEmpty() && engine.pendingCount()==0,"unexpected transaction"); }
        ObjectNode counters() { var row=GbXml.object(); service.metrics(row);return row; }
        Request make(String method,String call,String tag,long seq,String subtype,String body) throws Exception {
            String uri="sip:"+CHANNEL+"@127.0.0.1:5300";
            String wire=method+" "+uri+" SIP/2.0\r\nVia: SIP/2.0/UDP 127.0.0.1:"+COMMAND+";branch=z9hG4bK-"+call+"-"+seq+
                "\r\nFrom: <sip:"+SERVER+"@127.0.0.1>;tag=upper\r\nTo: <"+uri+">"+(tag==null?"":";tag="+tag)
                +"\r\nCall-ID: "+call+"@127.0.0.1\r\nCSeq: "+seq+" "+method+"\r\nMax-Forwards: 60\r\nContent-Length: 0\r\n\r\n";
            var req=SipFactory.getInstance().createMessageFactory().createRequest(wire);
            if (body!=null) req.setContent(body.getBytes(config.charset),SipRequestUtils.createContentTypeHeader("Application",subtype));
            return req;
        }
        Request notify(String body) throws Exception { return make("MESSAGE","msg"+(++serial),null,1,"MANSCDP+xml",body); }
        void finishNotice(Dialog dialog) throws Exception {
            var m=request("MESSAGE");
            String call=((CallIdHeader)m.getHeader(CallIdHeader.NAME)).getCallId();
            check(call.equals(((CallIdHeader)dialog.invite.getHeader(CallIdHeader.NAME)).getCallId())
                && dialog.tag.equals(((FromHeader)m.getHeader(FromHeader.NAME)).getTag())
                && "upper".equals(((ToHeader)m.getHeader(ToHeader.NAME)).getTag()),"121 must use original INVITE dialog");
            var notice=GbXml.read(m,config.charset);
            check("MediaStatus".equals(notice.command()) && CHANNEL.equals(notice.target())
                && notice.fields().path("NotifyType").asInt()==121,"natural end notification");
            ok(m); drain();pendingNone();
        }
        @Override public void close() { service.close(); media.close(); super.close(); }
    }

    private static final class Dialog {
        final Rig rig;
        final String call;
        final Request invite;
        String tag;
        Reservation lease;
        int sequence=1;
        Dialog(Rig rig,String sdp) throws Exception {
            this.rig=rig;
            call="call"+(++rig.serial);
            invite=rig.make("INVITE",call,null,1,"sdp",sdp);
            rig.receive(invite);
        }
        String answer() {
            rig.expect(100);
            rig.allocate();
            var ok=rig.expect(200);
            tag=((ToHeader)ok.getHeader(ToHeader.NAME)).getTag();
            lease=MediaFixture.last(rig.media);
            check(tag!=null && !tag.isEmpty() && lease.snapshot().path("status").asText().equals("reserved"),"answer tag and reservation");
            return new String(ok.getRawContent(),StandardCharsets.US_ASCII);
        }
        void signal(String method,String target,int n) throws Exception {
            rig.receive(rig.make(method,call,target,n,null,null));
        }
        void ack() throws Exception { signal("ACK",tag,1); }
        void bye() throws Exception { signal("BYE",tag,++sequence);rig.expect(200); }
        void info(int n,String op,String header,int status) throws Exception {
            String body=op+" RTSP/1.0\r\nCSeq: "+n+"\r\n"+header+"\r\n";
            rig.receive(rig.make("INFO",call,tag,++sequence,"MANSRTSP",body));
            var response=rig.expect(status);
            if (status==200) check(new String(response.getRawContent(),StandardCharsets.US_ASCII).contains("CSeq: "+n+"\r\n"),"INFO correlation");
        }
        ObjectNode view() { return state(rig.media,lease.sessionId()); }
    }

    private static void lifecycle() throws Exception {
        try(var r=new Rig()) {
            String offer=sdp("Play",MAIN,"a=rtcp:30001\r\n");
            var call=new Dialog(r,offer);
            String answer=call.answer();
            check(answer.contains("m=video "+call.lease.localPort()+" RTP/AVP 96") && answer.contains("a=sendonly")
                && answer.contains("y="+MAIN) && call.lease.localPort()!=call.lease.port(),"selected SDP");
            pass("LIVE-001","合法 INVITE 获得设备 tag 和匹配 SDP，协商本地动态端口");
            check(answer.contains("a=rtcp:"+(call.lease.localPort()+1)),"feedback port");
            r.receive(call.invite);
            check(Arrays.equals(r.expect(200).getRawContent(),answer.getBytes(StandardCharsets.US_ASCII)) && r.leases.isEmpty(),"replayed invitation");
            call.signal("ACK","wrong-tag",1);
            check(waiting(r.media)==0 && call.view().path("packets").asInt()==0,"before ACK");
            call.ack();call.ack();
            check(waiting(r.media)==1 && readers(r.media)==1,"one sender only");
            pass("LIVE-002","错误 tag 的 ACK 无效，匹配和重复 ACK 只提交一个发送者");
            call.bye();
            retired(r.media,call.lease.sessionId());
            check(readers(r.media)==0,"stop released");
            pass("LIVE-003","BYE 后会话与输出端口释放、发送速率清零");
            var again=new Dialog(r,offer);
            again.answer();again.ack();
            call.ack();call.bye();
            check(readers(r.media)==1 && again.view().path("active").asBoolean(),"old dialog interfered");
            pass("LIVE-014","重复邀请复用回执，重开后旧 ACK 与 BYE 不影响新会话");
            r.time.addAndGet(TimeUnit.SECONDS.toNanos(61));
            r.service.tick();
            retired(r.media,again.lease.sessionId());
            check(!r.engine.registered(D7) && readers(r.media)==0,"expired while streaming");
            pass("REG-006","模拟租期到期使身份离线并清退原有媒体租约");
        }
        try(var r=new Rig()) {
            var c=new Dialog(r,sdp("Play",MAIN,""));
            r.expect(100);
            c.signal("CANCEL",null,1);
            r.expect(200);r.expect(487);
            r.allocate();
            check(readers(r.media)==0 && r.counters().path("dialogs").asInt()==0,"late reservation cleanup");
            pass("LIVE-004","预留期间 CANCEL 返回 200 和 487，迟到的端口分配立即回收");
            for(String invalid:List.of("0000000000","0012","1123401001")) {new Dialog(r,sdp("Play",invalid,""));r.expect(488);}
            new Dialog(r,sdp("Play",MAIN,"").replace("30000","30040"));r.expect(488);
            new Dialog(r,sdp("Play",MAIN,"").replace("c=IN IP4 127.0.0.1","c=IN IP4 127.0.0.2"));r.expect(488);
            check(r.leases.isEmpty(),"invalid destination allocated");
            pass("LIVE-006","动态端口严格限制目标地址与范围，注册事务拒绝独立命令端口回执");
            var timeout=new Dialog(r,sdp("Play",MAIN,""));
            timeout.answer();
            r.service.tick(System.nanoTime()+TimeUnit.SECONDS.toNanos(5));
            retired(r.media,timeout.lease.sessionId());
            timeout.ack();
            check(readers(r.media)==0 && waiting(r.media)==0,"late ACK");
            pass("LIVE-015","ACK 截止后释放名额与端口，迟到 ACK 不再开流");
        }
    }

    private static void transports() throws Exception {
        for (String transport:List.of("udp","active","passive")) try (var r=new Rig()) {
            String setup=transport.equals("udp")?"a=rtcp:30001\r\n":"a=setup:"+(transport.equals("active")?"passive":"active")+"\r\na=connection:new\r\n";
            var c=new Dialog(r,sdp("Play",MAIN,setup));
            var answer=c.answer();
            check(c.lease.transport().equals(transport) && c.lease.ssrc()==Long.parseLong(MAIN),"negotiated transport/SSRC");
            if (!transport.equals("udp")) check(answer.contains("a=setup:"+transport) && answer.contains("TCP/RTP/AVP"),"TCP direction");
            c.ack();
            frames(r.media,c.lease,23,23,false,2200);
            r.service.tick();
            check(readers(r.media)==0,"closed transport");
            if(transport.equals("udp")) {
                pass("LIVE-010","协商 RTCP 端口，发送报告映射原包时间戳，接收报告读回丢包与抖动");
                pass("LIVE-005","RTP 包头 SSRC 与十进制协商值一致，零值、错位、错误历史位拒绝");
                pass("LIVE-007","UDP 模拟接收端重组跨编码块的 PS 帧，序号与 90 kHz 时钟连续");
            } else if(transport.equals("active")) pass("LIVE-008","上级 passive 对应设备主动 TCP，核对目标、媒体帧和释放");
            else pass("LIVE-009","上级 active 对应设备被动 TCP，核对 SDP、媒体帧和释放");
        }
        try(var r=new Rig()) {
            r.media.source("C1","main","hevc");
            var h=new Dialog(r,sdp("Play",MAIN,""));
            h.answer();h.ack();
            var sub=new Dialog(r,sdp("Play",SUB,"a=streamnumber:1\r\n"));
            sub.answer();sub.ack();
            check(h.lease.role().equals("main") && sub.lease.role().equals("sub") && !h.lease.sessionId().equals(sub.lease.sessionId())
                && h.lease.localPort()!=sub.lease.localPort() && readers(r.media)==2,"independent readers");
            frames(r.media,h.lease,4,4,true,300);
            check(readers(r.media)==1 && sub.view().path("active").asBoolean(),"parallel reader");
            frames(r.media,sub.lease,3,3,false,200);
            check(readers(r.media)==0,"all readers released");
            pass("LIVE-011","同一通道默认主流与 streamnumber 子流映射至各自编码源");
            pass("LIVE-012","HEVC 主流经 PS 封装由 Mock 接收端识别关键帧");
            pass("LIVE-013","双会话端口、SSRC 和发送游标隔离，停止一路后另一路继续输出");
        }
        try(var r=new Rig()) {
            var c=new Dialog(r,sdp("Play",MAIN,""));c.answer();c.ack();
            r.media.offline("C1");r.service.tick();
            retired(r.media,c.lease.sessionId());
            r.media.online("C1");
            var recovered=new Dialog(r,sdp("Play",MAIN,""));recovered.answer();recovered.ack();
            check(readers(r.media)==1 && !c.lease.sessionId().equals(recovered.lease.sessionId()),"recovery");
            pass("LIVE-016","断源后原租约失效，恢复后仅新邀请拥有会话");
        }
    }

    private static String iso(long seconds) { return Instant.ofEpochSecond(BASE+seconds).toString().replace("Z",""); }
    private static String search(int sn,int a,int b) {
        return GbXml.frame("Query","RecordInfo",""+sn,CHANNEL,
                GbXml.tag("StartTime",iso(a))+GbXml.tag("EndTime",iso(b))+GbXml.tag("Type","time"));
    }
    private static List<String> pages(Rig r,int sn,int from,int to,int n,int offset) throws Exception {
        r.receive(r.notify(search(sn,from,to)));r.expect(200);
        var pages=new ArrayList<String>();
        int count=0;
        do {
            Request page=r.request("MESSAGE");
            String xml=new String(page.getRawContent(),r.config.charset);
            check(xml.contains("<CmdType>RecordInfo</CmdType>") && xml.contains(GbXml.tag("SN",sn))
                && xml.contains(GbXml.tag("SumNum",n)) && xml.contains(GbXml.tag("DeviceID",CHANNEL)),"record correlation");
            int before=count;
            for (var item:xml.split("<Item>")) if(item.contains("</Item>")) {
                int start=30*(offset+count++);
                check(item.contains(GbXml.tag("StartTime",iso(start))) && item.contains(GbXml.tag("EndTime",iso(start+30)))
                    && item.contains(GbXml.tag("DeviceID",CHANNEL)),"interval or page order");
            }
            check(n==0 ? count==0 : count>before && count<=n && xml.contains("Num=\""+(count-before)+"\""),"page length");
            pages.add(xml);r.ok(page);r.drain();
        } while(count<n);
        r.pendingNone();return pages;
    }
    private static void records() throws Exception {
        try (var r=new Rig()) {
            pages(r,410,31,89,2,1);
            pass("PLAYBACK-001","通道地址校验，同 SN 返回时间窗内相交的两段录像");
            pages(r,411,180,210,0,6);
            pass("PLAYBACK-003","跨 UTC 日期区间可检索，紧邻末段右边界的空窗返回零条");
            var all=pages(r,412,0,180,6,0);
            check(all.size()>1 && all.equals(pages(r,412,0,180,6,0)),"retransmitted pages");
            r.receive(r.notify(search(413,0,180)));r.expect(200);
            r.feed(r.reply(r.request("MESSAGE"),500),PORT);r.drain();
            r.pendingNone();
            check(r.counters().path("incompleteResponses").asInt()==1,"missing page not tracked");
            pass("PLAYBACK-002","逐页核对总数、条数、顺序和重传一致性，失败回执中断后续分页并计数");
        }
    }
    private static Dialog history(Rig r,int length,boolean download) throws Exception {
        var call=new Dialog(r,sdp(download?"Download":"Playback",PAST,download?"a=downloadspeed:2\r\n":"")
                .replace(""+(BASE+125),""+(BASE+length)));
        check(call.answer().contains("t="+BASE+" "+(BASE+length)) && call.lease.from()==BASE*1000
                && call.lease.to()==(BASE+length)*1000,"archive time bounds");
        call.ack();
        return call;
    }
    private static void playback() throws Exception {
        try (var r=new Rig()) {
            var h=history(r,62,false);
            h.info(1,"PLAY","Range: npt=60-\r\n",200);
            h.info(2,"PLAY","Range: npt=63-\r\n",400);
            var live=new Dialog(r,sdp("Play",MAIN,""));live.answer();live.ack();
            frames(r.media,h.lease,0,20,false,1900);
            r.drain();r.finishNotice(h);
            check(live.view().path("active").asBoolean() && readers(r.media)==1,"sibling playback");
            MediaFixture.eof(r.media,h.lease.sessionId());r.drain();r.pendingNone();
            pass("PLAYBACK-004","核对回放时间窗、每帧 PS 结构、时钟、末帧内容时间");
            pass("PLAYBACK-010","拖动至第 60 秒，越界请求返回 400，保留末段 20 帧");
            pass("PLAYBACK-011","自然结束只发送一次 121 通知，同通道直播继续");
        }
        for (double speed:new double[]{2,0.5}) try (var r=new Rig()) {
            var h=history(r,2,false);
            h.info(1,"PLAY","Scale: "+speed+"\r\n",200);
            h.info(2,"PAUSE","PauseTime: now\r\n",200);
            check(h.view().path("status").asText().equals("paused") && h.view().path("contentMs").isNull()
                    && h.view().path("packets").asInt()==0,"paused position");
            whilePaused(r.media,()->{
                try { h.info(3,"PLAY","Range: npt=now-\r\n",200); }
                catch(Exception ex) { throw new AssertionError(ex); }
                check(h.view().path("speed").asDouble()==speed,"resume speed");
            });
            frames(r.media,h.lease,0,20,false,(long)(1900/speed));r.drain();r.finishNotice(h);
            if(speed==2) {
                pass("PLAYBACK-006","INFO 暂停期间推进虚拟时钟 500 毫秒，时标不前进且无包");
                pass("PLAYBACK-007","原位置续播保留倍速，未跳过首帧");
                pass("PLAYBACK-008","两倍速下 20 帧的首末包间隔为 950 毫秒");
            } else pass("PLAYBACK-009","半速下 20 帧的首末包间隔为 3800 毫秒");
        }
        try (var r=new Rig()) {
            var h=history(r,32,true);
            frames(r.media,h.lease,0,320,false,15950);
            r.drain();r.finishNotice(h);
            check(h.view().path("bytesSent").asInt()==320*(2713+36),"download length");
            pass("PLAYBACK-005","跨片段下载重组 320 个模拟访问单元，核对总字节和末帧");
            var partial=history(r,32,true);
            frames(r.media,partial.lease,8,8,false,350);r.service.tick();r.drain();r.pendingNone();
            check(!partial.view().path("reason").asText().equals("eof"),"partial completion");
            pass("PLAYBACK-012","完整下载仅末段完成后发出 121 通知，中断下载无完成回执");
            var early=history(r,32,false);
            early.bye();MediaFixture.eof(r.media,early.lease.sessionId());r.drain();r.pendingNone();
            check(readers(r.media)==0,"orphan");
            pass("PLAYBACK-013","BYE 先于 EOF，迟到回调不会生成完成通知");
        }
    }

    private static void talk() throws Exception {
        try(var r=new Rig()) {
            String message=GbXml.frame("Notify","Broadcast","81",D7,
                    GbXml.tag("SourceID",SERVER)+GbXml.tag("TargetID",CHANNEL));
            r.receive(r.notify(message));r.expect(200);
            Request reply=r.request("MESSAGE");
            check(new String(reply.getRawContent(),r.config.charset).contains("<Result>OK</Result>"),"broadcast rejected");
            r.ok(reply);r.drain();
            Request reverse=r.request("INVITE");
            var rx=MediaFixture.last(r.media);
            check(reverse.getRequestURI().toString().contains(SERVER) && rx.channel().equals("C1")
                    && rx.direction().equals("recvonly"),"source or target");
            var response=r.reply(reverse,200);
            ((ToHeader)response.getHeader(ToHeader.NAME)).setTag("sink");
            response.setContent(sdp("Audio",MAIN,"a=sendonly\r\n"),SipRequestUtils.createContentTypeHeader("application","sdp"));
            r.feed(response,PORT);r.drain();r.request("ACK");
            r.receive(r.notify(message));r.expect(200);r.pendingNone();
            check(readers(r.media)==1 && waiting(r.media)==1,"broadcast duplicated");
            pass("TALK-001","广播目标通道反邀指定音源，同 SN 重发不会引起第二次呼叫");
            var tx=new Dialog(r,sdp("Audio",SUB,""));tx.answer();tx.ack();
            check(readers(r.media)==2 && tx.lease.direction().equals("sendonly"),"pair setup");
            audio(r.media,rx,false,true);
            pass("TALK-002","反向广播接收 PCMA，先静音后音调，采样数与峰值可查");
            audio(r.media,tx.lease,true,false);
            r.service.tick();
            check(readers(r.media)==0,"paired teardown");
            io.github.lunasaw.devicesimulator.media.MediaContracts.verify("MEDIA-AUDIO-002");
            pass("TALK-003","独立上下行呼叫成对退出，核对双向 440 和 880 Hz 采样");
        }
        try(var r=new Rig()) {
            var one=new Dialog(r,sdp("Talk",MAIN,"a=sendonly\r\n"));
            check(one.answer().contains("a=recvonly"),"one way");
            one.ack();audio(r.media,one.lease,false,true);r.service.tick();
            pass("TALK-004","单向 Talk 仅接收 PCMA，无回送音频包");
            retired(r.media,one.lease.sessionId());
            reuse(r.media,one.lease.localPort());
            var both=new Dialog(r,sdp("Talk",SUB,"a=sendrecv\r\n"));
            check(both.answer().contains("a=sendrecv"),"duplex");
            both.ack();
            check(one.lease.localPort()==both.lease.localPort() && both.view().path("receivedPackets").asInt()==0,"port reuse");
            audio(r.media,both.lease,true,true);r.service.tick();
            pass("TALK-005","双向 Talk 分别统计发送、接收与解码，错误 SSRC 不计入");
            pass("TALK-006","PCMA 每包 160 个样本，时钟每包推进 160，丢包后继续解码");
            retired(r.media,both.lease.sessionId());
            check(readers(r.media)==0 && waiting(r.media)==0,"talk teardown");
            pass("TALK-008","释放后复用原端口，新会话计数清零，结束后无发送者");
        }
        io.github.lunasaw.devicesimulator.media.MediaContracts.verify("MEDIA-AUDIO-003");
        pass("TALK-007","虚拟时钟对比音频脉冲与视频闪帧、累计漂移和 PS 内 PTS");
    }

    public static void main(String[] args) throws Exception {
        lifecycle();
        transports();
        records();
        playback();
        talk();
    }
}
