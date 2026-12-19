package io.github.lunasaw.devicesimulator.gb;

import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.sip.address.SipURI;
import javax.sip.header.*;
import javax.sip.message.*;
import static org.mockito.Mockito.*;

/** The peer accepts and emits SIP bytes in memory. Nothing binds, sends to a network, or reads a credential file. */
public final class GbRegistrationContracts {
    static final String D7="34020000001320000007", D8="34020000001320000008";
    static final int PORT=5100, COMMAND=5101;

    static void check(boolean condition, String why) {
        if (!condition) throw new AssertionError(why);
    }
    private static void passed(String n,String text) {
        System.out.println("PASS\tGB-REG-"+n+"\t"+text);
    }
    static Properties properties() {
        var p=new Properties();
        p.setProperty("gb.lab.port",""+PORT);
        p.setProperty("gb.lab.commandPort",""+COMMAND);
        p.setProperty("gb.lab.mediaMinPort","30000");
        p.setProperty("gb.lab.mediaMaxPort","30031");
        p.setProperty("gb.lab.profile","2022");
        return p;
    }
    static byte[] bytes(Message m) { return ((SIPMessage)m).encodeAsBytes("UDP"); }

    static class Peer implements AutoCloseable {
        final AtomicLong time=new AtomicLong(1);
        final Queue<Message> sent=new ConcurrentLinkedQueue<>();
        final GbEngine engine;
        final GbSettings config;
        Peer(Properties p) throws Exception {
            config=new GbSettings(p,"lab");
            var socket=mock(DatagramSocket.class);
            when(socket.getLocalAddress()).thenReturn(InetAddress.getLoopbackAddress());
            when(socket.getLocalPort()).thenReturn(5300);
            doAnswer(invocation->{
                DatagramPacket packet=invocation.getArgument(0);
                check(packet.getAddress().isLoopbackAddress() && (packet.getPort()==PORT || packet.getPort()==COMMAND),"unexpected destination");
                var raw=Arrays.copyOfRange(packet.getData(),packet.getOffset(),packet.getOffset()+packet.getLength());
                sent.add(new StringMsgParser().parseSIPMessage(raw,true,true,null));
                return null;
            }).when(socket).send(any(DatagramPacket.class));
            engine=new GbEngine(config,id->"mock-"+id,socket,time::get);
        }
        Request request(String method) {
            Message m=sent.poll();
            check(m instanceof Request r && r.getMethod().equals(method),"missing "+method);
            return (Request)m;
        }
        void feed(Message m,int port) throws Exception { engine.acceptFrame(bytes(m),port); }
        Response reply(Request req,int code) { return SipRequestUtils.createResponse(code,req); }
        void ok(Request req) throws Exception { feed(reply(req,200),PORT); }
        void online() throws Exception {
            var start=engine.manualRegister(D7,60);
            ok(request("REGISTER"));
            check(start.join().accepted() && engine.registered(D7),"registration");
        }
        @Override public void close() { engine.close(); }
    }
    private static int expiry(Request req,String expected) {
        var header=(ContactHeader)req.getHeader(ContactHeader.NAME);
        var contact=(SipURI)header.getAddress().getURI();
        check(expected.equals(contact.getUser()) && contact.getPort()==5300,"Contact binding");
        int expires=header.getExpires();
        check(((ExpiresHeader)req.getHeader(ExpiresHeader.NAME)).getExpires()==expires,"expiry consistency");
        return expires;
    }
    private static void challenge(Peer peer,Request request,String nonce) throws Exception {
        var ch=peer.reply(request,401);
        ch.setHeader(SipRequestUtils.createHeader("WWW-Authenticate","Digest realm=\"gb-lab\", nonce=\""+nonce+"\", algorithm=MD5, qop=\"auth\""));
        ch.setHeader(SipRequestUtils.createHeader("X-GB-Ver","2.0"));
        peer.feed(ch,PORT);
    }
    private static void registration() throws Exception {
        try (var p=new Peer(properties())) {
            var d7=p.engine.manualRegister(D7,60);
            Request first=p.request("REGISTER");
            check(expiry(first,D7)==60 && !p.engine.registered(D7),"positive lease pending");
            var stale=p.reply(first,200);
            p.feed(stale,COMMAND);
            check(!d7.isDone() && p.engine.pendingCount()==1,"command port cannot complete registration");
            check(!p.engine.manualRegister(D7).join().accepted() && p.sent.isEmpty(),"serialized registration");
            var d8=p.engine.manualRegister(D8,60);
            Request second=p.request("REGISTER");
            challenge(p,first,"fixture-a");
            challenge(p,second,"fixture-b");
            Request retry=p.request("REGISTER"), other=p.request("REGISTER");
            AuthorizationHeader a=(AuthorizationHeader)retry.getHeader(AuthorizationHeader.NAME);
            AuthorizationHeader b=(AuthorizationHeader)other.getHeader(AuthorizationHeader.NAME);
            check(a!=null && b!=null && a.getUsername().equals(D7) && b.getUsername().equals(D8)
                    && a.getNonce().equals("fixture-a") && b.getNonce().equals("fixture-b")
                    && !a.getResponse().equals(b.getResponse()),"separate credentials and challenge");
            check(GbService.sequence(retry)>GbService.sequence(first) && GbService.call(first).equals(GbService.call(retry))
                    && !GbService.branch(first).equals(GbService.branch(retry)),"fresh retry");
            p.feed(stale,PORT);
            check(!d7.isDone() && p.engine.pendingCount()==2,"stale transaction ignored");
            p.feed(p.reply(other,403),PORT);
            check(d8.join().authenticationRejected() && !p.engine.registered(D8),"rejected camera offline");
            var ok=p.reply(retry,200);
            ok.setHeader(SipRequestUtils.createHeader("X-GB-Ver","3.0"));
            ok.setHeader(SipRequestUtils.createHeader("Expires","30"));
            p.feed(ok,PORT);
            check(d7.join().accepted() && p.engine.registered(D7) && p.engine.pendingCount()==0,"D7 online");
            passed("001","UDP 注册核对 Contact、租期、事务完成与唯一在线身份");
            passed("002","两设备独立挑战与认证，拒绝不污染已注册设备");
            p.feed(ok,PORT);
            check(p.engine.pendingCount()==0 && p.sent.isEmpty() && p.engine.registered(D7),"duplicate success");
            passed("008","并行重复注册、旧 CSeq 和重复成功响应不产生第二绑定");
            check(first.getHeader("X-GB-Ver").toString().contains("3.0") && "2.0".equals(p.engine.challengeVersion)
                && "3.0".equals(p.engine.responseVersion),"version negotiation");
            long deadline=p.engine.untilRenewalNanos(D7);
            check(deadline>0 && deadline<TimeUnit.SECONDS.toNanos(30),"negotiated expiry");
            Set<String> numbers=new HashSet<>();
            for (int i=0;i<3;i++) {
                p.time.addAndGet(1_000_000_000L);
                var sent=p.engine.tick(D7,false);
                var message=p.request("MESSAGE");
                var body=GbXml.read(message,p.config.charset);
                check("Keepalive".equals(body.command()) && "Notify".equals(body.root()) && D7.equals(body.target())
                    && "OK".equals(body.fields().path("Status").asText()) && numbers.add(body.sn()),"heartbeat identity/SN");
                p.ok(message);
                check(sent.join() && p.engine.untilRenewalNanos(D7)==deadline-1_000_000_000L*(i+1),"heartbeat cannot renew");
            }
            passed("004","三次心跳的身份、状态、递增序号和逐笔成功回执");
            p.time.addAndGet(p.engine.untilRenewalNanos(D7)+1);
            var pulse=p.engine.tick(D7,true);
            p.ok(p.request("MESSAGE"));
            check(pulse.join(),"renewal trigger");
            var renew=p.request("REGISTER");
            check(expiry(renew,D7)>0 && GbService.sequence(renew)>GbService.sequence(retry),"new REGISTER");
            p.ok(renew);
            check(p.engine.renewalsConfirmed()==1 && p.engine.untilRenewalNanos(D7)>0,"renewal");
            passed("003","心跳不推迟协商续期点，续期新事务完成后重新计算截止时间");
            check("unknown".equals(p.engine.responseVersion) && "2.0".equals(p.engine.challengeVersion),"missing version");
            passed("010","区分挑战和最终版本，缺失时保持 unknown");
            var stop=p.engine.manualUnregister(D7);
            var out=p.request("REGISTER");
            check(expiry(out,D7)==0,"logout expiry");
            challenge(p,out,"logout");
            var again=p.request("REGISTER");
            check(expiry(again,D7)==0 && again.getHeader(AuthorizationHeader.NAME)!=null,"authenticated logout");
            p.ok(again);
            check(stop.join().accepted() && !p.engine.registered(D7) && !p.engine.tick(D7,false).join()
                && !p.engine.manualUnregister(D7).join().accepted() && p.sent.isEmpty(),"binding removed");
            passed("005","注销挑战前后均为零租期，成功后停止心跳并释放绑定");
        }
    }
    private static void encoding() throws Exception {
        for (String profile:List.of("2016","2022")) {
            var options=properties();
            options.setProperty("gb.lab.profile",profile);
            try (var p=new Peer(options)) {
                p.online();
                String name="仓库东门摄像机";
                var response=p.engine.publish(D7,"DeviceInfo",GbXml.frame("Response","DeviceInfo","227",D7,GbXml.tag("DeviceName",name)));
                var m=p.request("MESSAGE");
                check(m.getRawContent().length==m.getContentLength().getContentLength()
                    && new String(m.getRawContent(),p.config.charset).length()<m.getRawContent().length
                    && name.equals(GbXml.read(m,p.config.charset).fields().path("DeviceName").asText()),"Chinese byte length and round trip");
                p.ok(m);
                check(response.join(),"encoded reply accepted");
            }
        }
        passed("011","2016 和 2022 中文消息按字节计长并由接收端解析还原");
    }
    private static void fragmented() throws Exception {
        byte[] packet="MESSAGE sip:x@127.0.0.1 SIP/2.0\r\nContent-Length: 4\r\n\r\nABCD".getBytes(StandardCharsets.US_ASCII);
        var joined=new ByteArrayOutputStream();
        joined.writeBytes(new byte[]{13,10});
        joined.writeBytes(packet);
        joined.writeBytes(packet);
        var chunks=new FilterInputStream(new ByteArrayInputStream(joined.toByteArray())) {
            @Override public synchronized int read(byte[] b,int off,int len) throws IOException { return super.read(b,off,Math.min(2,len)); }
        };
        for(int i=0;i<2;i++) check(Arrays.equals(packet,GbTcp.readFrame(chunks)),"fragment boundary");
        for (byte[] malformed:List.of(Arrays.copyOf(packet,packet.length-1),
                "TEST\r\nContent-Length: 4\r\nl: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII))) {
            try { GbTcp.readFrame(new ByteArrayInputStream(malformed)); throw new AssertionError("invalid frame accepted"); }
            catch (IOException expected) { /* a partial frame cannot escape to a subsequent connection */ }
        }
    }
    private static void reconnect() throws Exception {
        var config=properties();
        config.setProperty("gb.lab.commandPort",""+PORT);
        config.setProperty("gb.lab.transport","tcp");
        var port=mock(DevicePort.class);
        when(port.snapshot()).thenReturn(GbXml.object().put("gbId",D7));
        var timer=mock(ScheduledThreadPoolExecutor.class);
        var work=new AtomicReference<Runnable>();
        doAnswer(i->{work.set(i.getArgument(0));return null;}).when(timer).scheduleWithFixedDelay(any(),anyLong(),anyLong(),any());
        doAnswer(i->{i.<Runnable>getArgument(0).run();return null;}).when(timer).execute(any());
        when(timer.awaitTermination(anyLong(),any())).thenReturn(true);
        var engines=new ArrayList<GbEngine>();
        var plan=mock(GbPlan.class);
        try (var binding=new GbBinding(port,config,"lab",plan,timer,policy->{
            check(policy.tcp(),"TCP policy");
            var e=mock(GbEngine.class);
            when(e.manualRegister(D7,3600)).thenReturn(CompletableFuture.completedFuture(new GbEngine.Outcome("ack",200)));
            when(e.manualUnregister(D7)).thenReturn(CompletableFuture.completedFuture(new GbEngine.Outcome("ack",200)));
            engines.add(e);
            return e;
        })) {
            work.get().run();
            var old=engines.get(0);
            when(old.registered(D7)).thenReturn(true);
            check(binding.snapshot().path("registered").asBoolean(),"first connection");
            when(old.disconnected()).thenReturn(true);
            work.get().run();
            verify(old).close();
            check(engines.size()==2,"new connection");
            var next=engines.get(1);
            when(next.registered(D7)).thenReturn(true);
            check(binding.snapshot().path("registered").asBoolean() && binding.snapshot().path("reconnects").asInt()==1,"reconnected");
            passed("009","TCP 分段、粘包、截断和重复长度校验，断线回收旧连接后重新注册");
            binding.unregister();
            work.get().run();
            check(!binding.snapshot().path("registered").asBoolean() && engines.size()==2,"no unwanted reconnect");
            verify(next).manualUnregister(D7);
            verify(next).close();
            binding.register();
            work.get().run();
            check(engines.size()==3,"explicit registration resumes");
            passed("007","断线重连，显式注销后取消重试，再次注册分配新连接");
        }
    }
    public static void main(String[] args) throws Exception {
        registration();
        encoding();
        fragmented();
        reconnect();
        // REG-006 also checks that active media is withdrawn. It lives with the dialog contracts.
    }
}
