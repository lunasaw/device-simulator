package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.gb28181.common.entity.mansrtsp.ManSrtspParser;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.header.*;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.github.lunasaw.devicesimulator.gb.GbService.*;
import static io.github.lunasaw.devicesimulator.gb.GbXml.*;

/** Independent INVITE reservations. Only the owner dialog can start or release its media lease. */
final class GbDialogs implements AutoCloseable {
    private static final long SECOND=1_000_000_000L;
    static final ExecutorService RESERVATIONS=new ThreadPoolExecutor(0,4,10,TimeUnit.SECONDS,
            new SynchronousQueue<>(),r->{Thread t=new Thread(r,"gb-media-reserve"); t.setDaemon(true); return t;});
    private record Key(String call,String remote,String target) {}
    private static final class Session {
        final Key key;
        final String channelId,wireId;
        final GbOffer offer;
        final int sender;
        final AtomicBoolean finished=new AtomicBoolean();
        final long generation;
        Request invitation;
        Response answer;
        DeviceMedia.Session lease;
        long deadline=System.nanoTime()+4*SECOND,next,retry=SECOND/2,sequence;
        int inner=-1;
        boolean started,reverse;
        long pairedBy,closedAt;
        String tag=UUID.randomUUID().toString();

        Session(Key key,JsonNode channel,GbOffer offer,int sender,long generation) {
            this.key=key;
            channelId=text(channel,"channelId");
            wireId=text(channel,"gbId");
            this.offer=offer;
            this.sender=sender;
            this.generation=generation;
        }
    }

    private record Ended(String tag,long seq,int sender,long until) {}
    private final Map<Key,Session> active=new HashMap<>();
    private final Map<Key,Ended> ended=new LinkedHashMap<>();
    private final GbService service;
    private final GbSettings policy;
    volatile int size;
    private boolean closed;

    private final Executor reservations;

    GbDialogs(GbService service,Executor reservations) {
        this.reservations=reservations;
        this.service=service;
        policy=service.policy;
    }

    synchronized void handle(Request req,int sender,JsonNode dev) throws Exception {
        if (closed) return;
        String method=req.getMethod();
        Key key=new Key(call(req),from(req),target(req));
        var session=active.get(key);
        if (Request.BYE.equals(method) && session!=null && !session.reverse
                && !policy.serverId.equals(((javax.sip.address.SipURI)((FromHeader)req.getHeader(FromHeader.NAME)).getAddress().getURI()).getUser())) {
            service.reply(req,sender,481);
            return;
        }
        if (Request.INVITE.equals(method)) {
            if (session!=null || to(req)!=null || ended.containsKey(key)) { service.reply(req,sender,481); return; }
            if (policy.minPort==0) { service.reply(req,sender,488); return; }
            if (active.size()>=32) { service.reply(req,sender,503); return; }
            var channel=GbCommands.requireChannel(dev,key.target);
            if (req.getHeader(SubjectHeader.NAME) instanceof SubjectHeader subject
                    && !subject.getSubject().matches(text(channel,"gbId")+":[0-9]*,"+policy.serverId+":[0-9]*")) throw invalid();
            var offer=GbOffer.parse(req,text(channel,"gbId"),policy,false);
            if (!offer.historical() && !channel.path("online").asBoolean()) throw new IllegalStateException();
            var call=new Session(key,channel,offer,sender,service.generation());
            if (paired(call)) {
                if (partner(call,true)!=null) throw new IllegalStateException();
                call.pairedBy=System.nanoTime()+10*SECOND;
            }
            call.invitation=req;
            call.sequence=sequence(req);
            active.put(key,call);
            size=active.size();
            service.reply(req,sender,100);
            try { reservations.execute(()->reserve(call)); }
            catch (RejectedExecutionException busy) { fail(call,503); }
            return;
        }

        if (session==null && Request.BYE.equals(method)) {
            Ended previous=ended.get(key);
            if (previous!=null && previous.tag.equals(to(req)) && sender==previous.sender && sequence(req)>previous.seq) {
                service.reply(req,sender,200);
                return;
            }
            for (var candidate:active.values()) if (candidate.reverse && candidate.started && candidate.key.call.equals(key.call)
                    && candidate.wireId.equals(key.target) && from(req).equals(((ToHeader)candidate.answer.getHeader(ToHeader.NAME)).getTag())) {
                session=candidate;
                break;
            }
        }
        if (session==null || session.sender!=sender) {
            if (!Request.ACK.equals(method)) service.reply(req,sender,481);
            return;
        }
        if (Request.CANCEL.equals(method)) {
            if (session.reverse || sequence(req)!=sequence(session.invitation) || !branch(req).equals(branch(session.invitation))
                    || to(req)!=null) { service.reply(req,sender,481); return; }
            service.reply(req,sender,200);
            if (session.answer==null) fail(session,487);
            return;
        }
        if (session.answer==null || !session.tag.equals(to(req))) {
            if (!Request.ACK.equals(method)) service.reply(req,sender,481);
            return;
        }
        if (Request.ACK.equals(method)) {
            if (!session.started && !session.reverse && sequence(req)==sequence(session.invitation)) {
                try {
                    if (session.offer.speed()!=1) session.lease.control("speed",session.offer.speed());
                    session.lease.start();
                    session.started=true;
                } catch (RuntimeException failure) { remove(session); }
            }
        } else if (sequence(req)<=session.sequence) service.reply(req,sender,500);
        else if (Request.BYE.equals(method)) {
            remove(session);
            service.reply(req,sender,200);
        } else if (Request.INFO.equals(method) && session.started && session.offer.historical()) {
            session.sequence=sequence(req);
            control(req,sender,session);
        } else service.reply(req,sender,481);
    }

    private void reserve(Session session) {
        GbOffer offer=session.offer;
        try {
            var media=service.device.media();
            if (offer.historical() && offer.filter()!=0) {
                String expected=List.of("all","manual","alarm","time").get(offer.filter());
                for (var clip:media.query(session.channelId,offer.from(),offer.to()))
                    if (!clip.type().equals(expected)) throw invalid();
            }
            var lease=media.reserve(session.channelId,offer.role(),offer.purpose(),policy.mediaHost,offer.port(),offer.transport(),
                    Long.parseLong(offer.wireSsrc()),offer.pt(),offer.from(),offer.to(),offer.direction(),()->{
                        session.finished.set(true);
                        service.submit(session.generation,()->end(session));
                    });
            synchronized(this) {
                if (closed || active.get(session.key)!=session || !service.online() || service.generation()!=session.generation
                        || !service.submit(session.generation,()->answer(session))) {
                    lease.close();
                    return;
                }
                session.lease=lease;
            }
        } catch (RuntimeException error) {
            service.submit(session.generation,()->fail(session,error instanceof IllegalArgumentException?488:480));
        }
    }

    private synchronized void answer(Session session) {
        if (active.get(session.key)!=session) return;
        var lease=session.lease;
        try {
            if (!lease.active() || policy.inRange(lease.localPort()) || System.nanoTime()>=session.deadline) throw invalid();
            int rtcp=session.offer.rtcp()==0?0:lease.rtcp(session.offer.rtcp());
            if (policy.inRange(rtcp)) throw invalid();
            String sdp=session.offer.sdp(session.wireId,GbOffer.address(policy),lease.localPort(),rtcp);
            var response=SipRequestUtils.createResponse(200,session.invitation);
            ((ToHeader)response.getHeader(ToHeader.NAME)).setTag(session.tag);
            response.setHeader(SipRequestUtils.createContactHeader(session.key.target,service.engine.localIp()+":"+service.engine.sipPort()));
            response.setContent(sdp,SipRequestUtils.createContentTypeHeader("application","sdp"));
            session.answer=response;
            session.deadline=System.nanoTime()+3*SECOND;
            session.next=System.nanoTime()+session.retry;
            service.reply(session.invitation,session.sender,response);
        } catch (Exception failure) { fail(session,480); }
    }

    private void control(Request req,int sender,Session session) throws Exception {
        if (!(req.getHeader(ContentTypeHeader.NAME) instanceof ContentTypeHeader type)
                || !"application".equalsIgnoreCase(type.getContentType()) || !"MANSRTSP".equalsIgnoreCase(type.getContentSubType())
                || req.getRawContent()==null || req.getRawContent().length>1024) throw invalid();
        String raw=new String(req.getRawContent(),StandardCharsets.US_ASCII);
        var decoded=ManSrtspParser.parse(raw);
        var lines=raw.lines().filter(line->!line.isBlank()).toList();
        if (lines.isEmpty() || !lines.get(0).matches("(PLAY|PAUSE|TEARDOWN) RTSP/1\\.0")
                || decoded.getCSeq()==null || decoded.getCSeq()<=session.inner) throw invalid();
        var headers=new HashSet<String>();
        for (String line:lines.subList(1,lines.size())) {
            if (!line.matches("(CSeq|Scale|PauseTime|Range): *[^ ]+") || !headers.add(line.split(":",2)[0])) throw invalid();
        }
        int seq=decoded.getCSeq();
        var answer=SipRequestUtils.createResponse(200,req);
        answer.setContent("RTSP/1.0 200 OK\r\nCSeq: "+seq+"\r\n\r\n",SipRequestUtils.createContentTypeHeader("Application","MANSRTSP"));
        switch (decoded.getMethod()) {
            case "PAUSE" -> {
                if (headers.size()!=2 || !"now".equals(decoded.getPauseTime())) throw invalid();
                session.lease.control("pause",0);
            }
            case "PLAY" -> {
                String range=decoded.getRange();
                if (headers.size()!=2) throw invalid();
                if (decoded.getScale()!=null) session.lease.control("speed",decoded.getScale());
                else if ("npt=now-".equals(range)) session.lease.control("resume",0);
                else if (range!=null && range.matches("npt=[0-9]{1,5}(\\.[0-9]{1,3})?-"))
                    session.lease.control("seek",Double.parseDouble(range.substring(4,range.length()-1)));
                else throw invalid();
            }
            case "TEARDOWN" -> { if (headers.size()!=1) throw invalid(); remove(session); }
            default -> throw invalid();
        }
        session.inner=seq;
        service.reply(req,sender,answer);
    }

    synchronized void broadcast(GbXml q,JsonNode dev) {
        String source=text(q.fields(),"SourceID");
        if (closed || active.size()>=32 || policy.minPort==0 || !policy.audioSourceId.equals(source)) throw invalid();
        var channel=GbCommands.requireChannel(dev,q.target());
        if (!channel.path("online").asBoolean()) throw new IllegalStateException();
        String wire=text(channel,"gbId");
        String ssrc="0"+wire.substring(3,8)+ThreadLocalRandom.current().nextInt(1000,10000);
        var offer=new GbOffer("Play","talk","main","recvonly","udp",8,0,ssrc,0,0,0,0,1,0,0);
        var key=new Key(UUID.randomUUID()+"@"+service.engine.localIp(),source,wire);
        var session=new Session(key,channel,offer,policy.port,service.generation());
        session.reverse=true;
        if (paired(session)) {
            if (partner(session,true)!=null) throw new IllegalStateException();
            session.pairedBy=System.nanoTime()+10*SECOND;
        }
        session.lease=service.device.media().reserve(session.channelId,"main","talk",policy.mediaHost,0,"udp",
                Long.parseLong(ssrc),8,0,0,"recvonly",()->{});
        if (policy.inRange(session.lease.localPort())) { session.lease.close(); throw invalid(); }
        active.put(key,session);
        size=active.size();
        service.submit(session.generation,()->service.engine.publish(service.id,"Broadcast",q.response(tag("Result","OK")))
                .whenComplete((ok,error)->service.submit(session.generation,()->reverse(session,Boolean.TRUE.equals(ok)))));
    }

    private synchronized void reverse(Session session,boolean accepted) {
        if (active.get(session.key)!=session) return;
        try {
            if (!accepted) { remove(session); return; }
            String sdp=session.offer.sdp(session.wireId,GbOffer.address(policy),session.lease.localPort(),0);
            var invite=service.engine.invitation(service.id,session.wireId,session.key.remote,session.key.call,sdp);
            session.invitation=invite;
            session.tag=from(invite);
            service.engine.invite(invite).whenComplete((response,error)->service.submit(session.generation,()->connected(session,response)));
        } catch (Exception e) { remove(session); }
    }

    private synchronized void connected(Session session,Response response) {
        if (active.get(session.key)!=session) return;
        try {
            if (response==null) { remove(session); return; }
            service.engine.outbound(service.id,session.invitation,response,false);
            if (response.getStatusCode()>=300) { remove(session); return; }
            session.answer=response;
            var reply=GbOffer.parse(response,session.key.remote,policy,true);
            session.lease.peer(reply.port());
            session.lease.start();
            session.started=true;
        } catch (Exception e) {
            if (session.answer!=null) terminate(session);
            remove(session);
        }
    }

    private void terminate(Session session) {
        try { service.engine.outbound(service.id,session.invitation,session.answer,true); }
        catch(Exception ignored) { /* never retain the local lease for a failed remote BYE */ }
    }

    private synchronized void end(Session session) {
        if (active.get(session.key)!=session) return;
        if (session.started && session.finished.get() && session.offer.historical()) {
            service.engine.mediaEnd(service.id,session.invitation,session.answer,frame("Notify","MediaStatus",service.engine.serial(service.id),
                    session.wireId,tag("NotifyType",121)));
        }
        remove(session);
    }

    private boolean paired(Session s) { return policy.pairAudio && "talk".equals(s.offer.purpose()) && "Play".equals(s.offer.name()); }

    private Session partner(Session s,boolean sameDirection) {
        for (var other:active.values()) if (other!=s && paired(other) && other.channelId.equals(s.channelId)
                && (other.reverse==s.reverse)==sameDirection) return other;
        return null;
    }

    synchronized void tick(long now) {
        ended.values().removeIf(v->v.until<=now);
        for (var s:List.copyOf(active.values())) {
            if (active.get(s.key)!=s) continue;
            if (s.started && s.pairedBy!=0 && now>=s.pairedBy && partner(s,false)==null) {
                if (s.reverse) terminate(s);
                remove(s);
            } else if (!s.started && now>=s.deadline) fail(s,480);
            else if (s.lease!=null && !s.lease.active()) {
                if (s.offer.historical() && !s.finished.get()) {
                    if (s.closedAt==0) s.closedAt=now;
                    if (now-s.closedAt<SECOND/2) continue;
                }
                if (s.reverse && s.answer!=null) terminate(s);
                end(s);
            } else if (!s.reverse && !s.started && s.answer!=null && now>=s.next && !policy.tcp()) {
                service.send(s.answer,s.sender);
                s.retry=Math.min(s.retry*2,4*SECOND);
                s.next=now+s.retry;
            }
        }
    }

    private synchronized void fail(Session s,int code) {
        if (active.get(s.key)!=s) return;
        if (!s.reverse && s.answer==null) service.reply(s.invitation,s.sender,code);
        remove(s);
    }

    private void remove(Session s) {
        if (!active.remove(s.key,s)) return;
        if (s.lease!=null) s.lease.close();
        if (s.answer!=null && !s.reverse && ended.size()<256)
            ended.put(s.key,new Ended(s.tag,s.sequence,s.sender,System.nanoTime()+32*SECOND));
        if (paired(s)) {
            var sibling=partner(s,false);
            if (sibling!=null) {
                if (sibling.reverse && sibling.answer!=null) terminate(sibling);
                if (!sibling.reverse && sibling.answer==null) fail(sibling,480);
                else remove(sibling);
            }
        }
        size=active.size();
    }

    synchronized void clear() {
        for (var s:List.copyOf(active.values())) remove(s);
        ended.clear();
    }

    @Override public synchronized void close() { closed=true; clear(); }
}
