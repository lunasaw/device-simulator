package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.address.SipURI;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.net.InetSocketAddress;
import java.text.ParseException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Receives only requests that already arrived on the connected, pinned lab SIP socket. */
public final class LabLiveDispatcher implements AutoCloseable {
    private static final String LOOPBACK="127.0.0.1";
    private static final int SESSION_LIMIT=1;
    private static final Duration ONLINE_CHECK=Duration.ofSeconds(1);
    private static final int HISTORY_LIMIT=32;
    private static final long HISTORY_NS=TimeUnit.SECONDS.toNanos(32);
    private final LabLiveNegotiation negotiation, commandNegotiation;
    private final Configuration config;
    private final String platform;
    private final int peerSipPort,commandPort,localSipPort;
    private final Predicate<String> isOnline;
    private final Consumer<Response> reply;
    private final Duration handshakeLimit;
    private final ScheduledThreadPoolExecutor deadlines;
    private final LinkedHashMap<DialogKey,Session> sessions=new LinkedHashMap<>();
    private int active;
    private boolean closed;

    /** Deployment-only injection. RTP ports are pinned before any SIP request is seen. */
    public static final class Configuration {
        private final RtpReceiverPolicy receiver;
        private final int localRtpPort;
        private final MediaLeaseProvider provider;

        public Configuration(RtpReceiverPolicy receiver,int localRtpPort,MediaLeaseProvider provider) {
            this.provider=Objects.requireNonNull(provider);
            if(localRtpPort<1024 || localRtpPort>65535) throw new IllegalArgumentException("Invalid local RTP port");
            this.receiver=Objects.requireNonNull(receiver).excluding(localRtpPort);
            this.localRtpPort=localRtpPort;
        }
        public int localRtpPort() { return localRtpPort; }
        public MediaLeaseProvider provider() { return provider; }
    }

    /** The only selectable source is a built-in synthetic PS fixture, never a URI/path from SIP. */
    public record FixtureSpec(String sessionToken,String channelId,InetSocketAddress destination,
                              int localRtpPort,int payloadType,long ssrc,int leaseSeconds) {}

    @FunctionalInterface public interface MediaLeaseProvider {
        /** Reserve a unique lease without sending media; must return promptly and never block the SIP receiver. */
        CompletionStage<MediaLease> reserve(FixtureSpec fixture);
    }

    public interface MediaLease {
        /** Starts on ACK and returns promptly. The stage completes when sending ends or fails. */
        CompletionStage<Void> start();
        /** Idempotent nonblocking release. Any asynchronous local sender startup must be fenced against release. */
        void release();
    }

    public LabLiveDispatcher(String platform,int peerSipPort,int localSipPort,Configuration config,
            Predicate<String> isOnline,Consumer<Response> reply) {
        this(platform,peerSipPort,peerSipPort,localSipPort,config,isOnline,reply);
    }

    public LabLiveDispatcher(String platform,int peerSipPort,int commandPort,int localSipPort,Configuration config,
            Predicate<String> isOnline,Consumer<Response> reply) {
        this(platform,peerSipPort,commandPort,localSipPort,config,isOnline,reply,Duration.ofSeconds(3));
    }

    LabLiveDispatcher(String platform,int peerSipPort,int commandPort,int localSipPort,Configuration config,
            Predicate<String> isOnline,Consumer<Response> reply,Duration handshakeLimit) {
        this.config=Objects.requireNonNull(config);
        this.negotiation=new LabLiveNegotiation(platform,peerSipPort,localSipPort,config.receiver,config.localRtpPort);
        this.commandPort=commandPort;
        this.commandNegotiation=commandPort==peerSipPort?negotiation:
                new LabLiveNegotiation(platform,commandPort,localSipPort,config.receiver,config.localRtpPort);
        this.platform=platform;
        this.peerSipPort=peerSipPort;
        this.localSipPort=localSipPort;
        this.isOnline=Objects.requireNonNull(isOnline);
        this.reply=Objects.requireNonNull(reply);
        this.handshakeLimit=Objects.requireNonNull(handshakeLimit);
        if(handshakeLimit.isZero() || handshakeLimit.isNegative()) throw new IllegalArgumentException();
        deadlines=new ScheduledThreadPoolExecutor(1,r->{
            var worker=new Thread(r,"gb-lab-media-deadlines");
            worker.setDaemon(true);
            return worker;
        });
        deadlines.setRemoveOnCancelPolicy(true);
    }

    public void handle(Request request) { handle(request,peerSipPort); }

    public synchronized void handle(Request request,int sourcePort) {
        if(closed || (sourcePort!=peerSipPort && sourcePort!=commandPort)) return;
        var inbound=read(request,sourcePort);
        if(inbound==null) return;
        evictExpired();
        var session=sessions.get(inbound.key);
        switch(request.getMethod()) {
            case Request.INVITE -> invite(request,inbound,session);
            case Request.ACK -> ack(inbound,session);
            case Request.CANCEL -> cancel(request,inbound,session);
            case Request.BYE -> bye(request,inbound,session);
            default -> { }
        }
    }

    private void invite(Request request,Inbound in,Session existing) {
        if(in.toTag!=null || !isOnline.test(in.device)) return;
        if(existing!=null) {
            if(existing.matchesTransaction(in)) emit(existing.finalInvite!=null?existing.finalInvite:existing.trying);
            return;
        }
        if(active>=SESSION_LIMIT) {
            emit(response(Response.SERVICE_UNAVAILABLE,request,null));
            return;
        }
        String localTag=UUID.randomUUID().toString();
        final LabLiveNegotiation.OfferAnswer offer;
        var parser=in.key.sourcePort==peerSipPort?negotiation:commandNegotiation;
        try { offer=parser.negotiate(request,in.device,localTag); }
        catch(IllegalArgumentException e) { emit(response(Response.NOT_ACCEPTABLE_HERE,request,null)); return; }

        var session=new Session(in,request,offer,localTag,response(Response.TRYING,request,null));
        // One active slot includes reservations. At admission all cached dialogs are finished.
        if(sessions.size()>=HISTORY_LIMIT) sessions.remove(sessions.keySet().iterator().next());
        sessions.put(in.key,session);
        active++;
        emit(session.trying);
        arm(session,handshakeLimit);
        var spec=new FixtureSpec(localTag,in.channel,offer.destination(),config.localRtpPort,
                offer.payloadType(),offer.ssrc(),offer.leaseSeconds());
        final CompletionStage<MediaLease> reserved;
        try { reserved=Objects.requireNonNull(config.provider.reserve(spec)); }
        catch(RuntimeException e) { reservationComplete(session,null); return; }
        reserved.whenComplete((lease,error)->reservationComplete(session,error==null?lease:null));
    }

    private synchronized void reservationComplete(Session session,MediaLease lease) {
        if(closed || session.phase!=Phase.RESERVING) {
            release(lease);
            return;
        }
        if(lease==null || !isOnline.test(session.initial.device)) {
            release(lease);
            finalError(session,Response.TEMPORARILY_UNAVAILABLE);
            return;
        }
        session.lease=lease;
        session.phase=Phase.AWAITING_ACK;
        session.finalInvite=session.offer.answer();
        arm(session,handshakeLimit);
        scheduleAckRetry(session,session.epoch,500);
        emit(session.finalInvite);
    }

    private void scheduleAckRetry(Session session,long epoch,long millis) {
        session.retransmission=deadlines.schedule(()->retryAnswer(session,epoch,millis),millis,TimeUnit.MILLISECONDS);
    }

    private synchronized void retryAnswer(Session session,long epoch,long millis) {
        if(session.epoch!=epoch || session.phase!=Phase.AWAITING_ACK) return;
        emit(session.finalInvite);
        scheduleAckRetry(session,epoch,Math.min(4000,millis*2));
    }

    private void ack(Inbound in,Session session) {
        if(session==null || session.phase!=Phase.AWAITING_ACK || !session.matchesDialog(in)
                || session.initial.sequence!=in.sequence) return;
        if(!isOnline.test(in.device)) { retire(session); return; }
        session.phase=Phase.ACTIVE;
        if(session.retransmission!=null) session.retransmission.cancel(false);
        arm(session,ONLINE_CHECK);
        try {
            session.lease.start().whenComplete((unused,error)->mediaEnded(session));
        } catch(RuntimeException cause) { retire(session); }
    }

    public synchronized boolean playing() {
        return sessions.values().stream().anyMatch(session->session.phase==Phase.ACTIVE);
    }

    private synchronized void mediaEnded(Session session) {
        if(session.phase==Phase.ACTIVE) retire(session);
    }

    private void cancel(Request request,Inbound in,Session session) {
        if(session==null || in.toTag!=null || !session.matchesTransaction(in)) return;
        emit(response(Response.OK,request,session.localTag));
        // Once a final INVITE response has gone out, CANCEL cannot invalidate that dialog.
        if(session.phase==Phase.RESERVING) finalError(session,Response.REQUEST_TERMINATED);
    }

    private void bye(Request request,Inbound in,Session session) {
        if(session==null) {
            if(in.toTag!=null) emit(response(Response.CALL_OR_TRANSACTION_DOES_NOT_EXIST,request,null));
            return;
        }
        if(!session.matchesDialog(in) || in.sequence<=session.initial.sequence) return;
        if(session.byeResponse!=null) {
            if(in.sequence==session.byeSequence && in.branch.equals(session.byeBranch)) emit(session.byeResponse);
            return;
        }
        // A valid BYE may arrive after the sender ended or the device went offline.
        if(session.finalInvite==null || session.finalInvite.getStatusCode()!=Response.OK) return;
        session.byeSequence=in.sequence;
        session.byeBranch=in.branch;
        session.byeResponse=response(Response.OK,request,session.localTag);
        retire(session);
        emit(session.byeResponse);
    }

    public synchronized void withdraw(String deviceId) {
        for(var session:sessions.values()) if(session.initial.device.equals(deviceId)) {
            if(session.phase==Phase.RESERVING) finalError(session,Response.REQUEST_TERMINATED);
            else retire(session);
        }
    }

    private void arm(Session session,Duration duration) {
        if(session.timer!=null) session.timer.cancel(false);
        long epoch=++session.epoch;
        session.timer=deadlines.schedule(()->expire(session,epoch),duration.toNanos(),TimeUnit.NANOSECONDS);
    }

    private synchronized void expire(Session session,long epoch) {
        if(session.epoch!=epoch || session.phase==Phase.DONE) return;
        if(session.phase==Phase.RESERVING) finalError(session,Response.REQUEST_TIMEOUT);
        else if(session.phase==Phase.ACTIVE && isOnline.test(session.initial.device)) arm(session,ONLINE_CHECK);
        else retire(session);
    }

    private void finalError(Session session,int status) {
        session.finalInvite=response(status,session.invite,session.localTag);
        retire(session);
        emit(session.finalInvite);
    }

    private void retire(Session session) {
        if(session.phase==Phase.DONE) return;
        session.phase=Phase.DONE;
        session.terminalAt=System.nanoTime();
        if(session.timer!=null) session.timer.cancel(false);
        if(session.retransmission!=null) session.retransmission.cancel(false);
        active--;
        var lease=session.lease;
        session.lease=null;
        release(lease);
    }

    private void evictExpired() {
        long now=System.nanoTime();
        sessions.values().removeIf(session->session.phase==Phase.DONE && now-session.terminalAt>=HISTORY_NS);
    }

    private void emit(Response response) {
        try { reply.accept(response); }
        catch(RuntimeException ignored) { /* UDP retransmissions use cached same-transaction responses. */ }
    }

    private static void release(MediaLease lease) {
        if(lease!=null) {
            try { lease.release(); }
            catch(RuntimeException ignored) { /* provider owns durable failure evidence */ }
        }
    }

    private static Response response(int status,Request request,String tag) {
        var response=SipRequestUtils.createResponse(status,request);
        if(tag!=null) {
            try { ((ToHeader)response.getHeader(ToHeader.NAME)).setTag(tag); }
            catch(ParseException impossible) { throw new IllegalStateException("Invalid generated dialog tag",impossible); }
        }
        return response;
    }

    private Inbound read(Request request,int sourcePort) {
        if(request==null || !(request.getHeader(CallIdHeader.NAME) instanceof CallIdHeader call)
                || !(request.getHeader(CSeqHeader.NAME) instanceof CSeqHeader sequence)
                || !request.getMethod().equals(sequence.getMethod()) || sequence.getSeqNumber()<1
                || !(request.getHeader(FromHeader.NAME) instanceof FromHeader from)
                || !(request.getHeader(ToHeader.NAME) instanceof ToHeader to)
                || !(request.getHeader(ViaHeader.NAME) instanceof ViaHeader via)
                || !"UDP".equals(via.getTransport()) || !LOOPBACK.equals(via.getHost()) || via.getPort()!=sourcePort
                || via.getBranch()==null || !via.getBranch().matches("z9hG4bK[A-Za-z0-9._+%-]{1,96}")
                || call.getCallId()==null || call.getCallId().length()>160
                || from.getTag()==null || !from.getTag().matches("[A-Za-z0-9._+%-]{1,96}")
                || !endpoint(from.getAddress().getURI(),platform,sourcePort)
                || !(request.getRequestURI() instanceof SipURI target) || target.getUser()==null
                || !target.getUser().matches("[0-9]{10}131[0-9]{7}") || !endpoint(target,target.getUser(),localSipPort)
                || !endpoint(to.getAddress().getURI(),target.getUser(),localSipPort)
                || (!Request.INVITE.equals(request.getMethod()) && request.getRawContent()!=null
                    && request.getRawContent().length!=0)) return null;
        String channel=target.getUser();
        String device=channel.substring(0,10)+"132"+channel.substring(13);
        return new Inbound(new DialogKey(call.getCallId(),from.getTag(),sourcePort),device,channel,
                to.getTag(),via.getBranch(),sequence.getSeqNumber());
    }

    private static boolean endpoint(javax.sip.address.URI address,String user,int port) {
        return address instanceof SipURI sip && !sip.isSecure() && user.equals(sip.getUser())
                && LOOPBACK.equals(sip.getHost()) && port==sip.getPort();
    }

    @Override public synchronized void close() {
        if(closed) return;
        closed=true;
        sessions.values().forEach(this::retire);
        sessions.clear();
        deadlines.shutdownNow();
    }

    private enum Phase { RESERVING, AWAITING_ACK, ACTIVE, DONE }
    private record DialogKey(String callId,String fromTag,int sourcePort) {}
    private record Inbound(DialogKey key,String device,String channel,String toTag,String branch,long sequence) {}

    private static final class Session {
        final Inbound initial;
        final Request invite;
        final LabLiveNegotiation.OfferAnswer offer;
        final String localTag;
        final Response trying;
        Phase phase=Phase.RESERVING;
        MediaLease lease;
        Response finalInvite,byeResponse;
        String byeBranch;
        long byeSequence,epoch,terminalAt;
        ScheduledFuture<?> timer,retransmission;

        Session(Inbound initial,Request invite,LabLiveNegotiation.OfferAnswer offer,String localTag,Response trying) {
            this.initial=initial; this.invite=invite; this.offer=offer; this.localTag=localTag; this.trying=trying;
        }

        boolean matchesTransaction(Inbound candidate) {
            return initial.channel.equals(candidate.channel) && initial.sequence==candidate.sequence
                    && initial.branch.equals(candidate.branch);
        }

        boolean matchesDialog(Inbound candidate) {
            return initial.channel.equals(candidate.channel) && localTag.equals(candidate.toTag);
        }
    }
}
