package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import org.junit.jupiter.api.Test;

import javax.sip.header.CSeqHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

final class LabPlaybackDispatcherTest {
    private static final String PLATFORM = "34020000002000000001";
    private static final String DEVICE = "34020000001320000001";
    private static final String CHANNEL = "34020000001310000001";

    @Test void matchingAckStartsExactlyOnceAndMatchingByeReleasesExactlyOnce() throws Exception {
        var answers=new ArrayList<Response>();
        var lease=new Lease();
        var requested=new AtomicInteger();
        try(var dispatcher=dispatcher(id->DEVICE.equals(id), specimen->{
            assertEquals(CHANNEL,specimen.channelId());
            assertEquals("127.0.0.1",specimen.destination().getAddress().getHostAddress());
            assertEquals(21000,specimen.destination().getPort());
            requested.incrementAndGet();
            return CompletableFuture.completedFuture(lease);
        },answers,Duration.ofSeconds(2))) {
            var invite=invite("dialog-one");
            dispatcher.handle(invite);
            assertEquals(List.of(100,200),codes(answers));
            var tag=tag(answers.get(1));
            dispatcher.handle(invite);
            assertEquals(1,requested.get());
            assertEquals(tag,tag(answers.get(2)));
            long seq=sequence(invite);
            dispatcher.handle(control(invite,"ACK",seq+1,tag,"new-ack"));
            dispatcher.handle(control(invite,"ACK",seq,"wrong-tag","new-ack"));
            dispatcher.handle(control(invite("dialog-other"),"ACK",seq,tag,"new-ack"));
            assertEquals(0,lease.starts.get());
            var ack=control(invite,"ACK",seq,tag,"new-ack");
            dispatcher.handle(ack);
            dispatcher.handle(ack);
            assertEquals(1,lease.starts.get());

            dispatcher.handle(control(invite,"BYE",seq,tag,"new-bye"));
            assertEquals(0,lease.releases.get());
            var bye=control(invite,"BYE",seq+1,tag,"new-bye");
            dispatcher.handle(bye);
            dispatcher.handle(bye);
            assertEquals(1,lease.releases.get());
            assertEquals(200,answers.get(answers.size()-1).getStatusCode());
        }
        assertEquals(1,lease.releases.get());
    }

    @Test void cancelCorrelatesOriginalBranchAndReleasesLateReservationWithoutStarting() throws Exception {
        var answers=new ArrayList<Response>();
        var queued=new CompletableFuture<LabPlaybackDispatcher.MediaLease>();
        var lease=new Lease();
        try(var dispatcher=dispatcher(id->true, specimen->queued, answers,Duration.ofSeconds(2))) {
            var invite=invite("cancel-one");
            dispatcher.handle(invite);
            long seq=sequence(invite);
            dispatcher.handle(control(invite,"CANCEL",seq,null,"incorrect-branch"));
            assertEquals(List.of(100),codes(answers));
            dispatcher.handle(control(invite,"CANCEL",seq,null,null));
            assertEquals(List.of(100,200,487),codes(answers));
            queued.complete(lease);
            assertEquals(1,lease.releases.get());
            assertEquals(0,lease.starts.get());
            assertEquals(List.of(100,200,487),codes(answers));
        }
    }

    @Test void offlineDevicesNeverReserveAndUnacknowledgedOfferExpires() throws Exception {
        var answers=new java.util.concurrent.CopyOnWriteArrayList<Response>();
        var online=new java.util.concurrent.atomic.AtomicBoolean();
        var lease=new Lease();
        var requested=new AtomicInteger();
        try(var dispatcher=dispatcher(id->online.get(), specimen->{
            requested.incrementAndGet(); return CompletableFuture.completedFuture(lease);
        },answers,Duration.ofMillis(120))) {
            dispatcher.handle(invite("offline"));
            assertEquals(0,requested.get());
            online.set(true);
            dispatcher.handle(invite("ack-timeout"));
            assertEquals(1,requested.get());
            await(()->lease.releases.get()==1);
            assertEquals(0,lease.starts.get());
        }
    }

    @Test void capsConcurrentPortLeaseAndRetransmitsSameFinalResponseWhileWaitingForAck() throws Exception {
        var answers=new java.util.concurrent.CopyOnWriteArrayList<Response>();
        var lease=new Lease();
        var allocations=new AtomicInteger();
        try(var dispatcher=dispatcher(id->true, specimen->{
            allocations.incrementAndGet(); return CompletableFuture.completedFuture(lease);
        },answers,Duration.ofSeconds(2))) {
            var invite=invite("play-first");
            dispatcher.handle(invite);
            dispatcher.handle(invite("play-second"));
            assertEquals(List.of(100,200,503),codes(answers));
            assertEquals(1,allocations.get());
            await(()->answers.size()>=4);
            assertEquals(200,answers.get(3).getStatusCode());
            assertEquals(tag(answers.get(1)),tag(answers.get(3)));
            assertEquals(0,lease.starts.get());
            dispatcher.handle(control(invite,"ACK",sequence(invite),tag(answers.get(1)),"legit-ack"));
            assertEquals(1,lease.starts.get());
        }
        assertEquals(1,lease.releases.get());
    }

    private static LabPlaybackDispatcher dispatcher(java.util.function.Predicate<String> online,
            LabPlaybackDispatcher.MediaLeaseProvider provider,List<Response> answers,Duration timeout) {
        return new LabPlaybackDispatcher(PLATFORM,15560,15561,
                new LabPlaybackDispatcher.Configuration(21000,21002,provider),online,answers::add,timeout);
    }
    private static Request invite(String call) {
        String sdp="v=0\r\no="+PLATFORM+" 0 0 IN IP4 127.0.0.1\r\ns=Playback\r\nu="+CHANNEL
            +":0\r\nc=IN IP4 127.0.0.1\r\nt=1760000000 1760000008\r\nm=video 21000 RTP/AVP 96\r\n"
            +"a=recvonly\r\na=rtpmap:96 PS/90000\r\ny=1010000001\r\n";
        var request=SipRequestBuilderFactory.createPlaybackInviteRequest(
            FromDevice.getInstance(PLATFORM,"127.0.0.1",15560),ToDevice.getInstance(CHANNEL,"127.0.0.1",15561),
            sdp,CHANNEL+":1010000001,"+PLATFORM+":0",call+"@127.0.0.1");
        try { ((ViaHeader)request.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-"+call); }
        catch(java.text.ParseException e) { throw new AssertionError(e); }
        return request;
    }
    private static Request control(Request invite,String method,long seq,String tag,String branch) throws Exception {
        var copy=(Request)invite.clone();
        copy.setMethod(method);
        var cseq=(CSeqHeader)copy.getHeader(CSeqHeader.NAME);
        cseq.setMethod(method); cseq.setSeqNumber(seq);
        if(tag!=null) ((ToHeader)copy.getHeader(ToHeader.NAME)).setTag(tag);
        if(branch!=null) ((ViaHeader)copy.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-"+branch);
        copy.removeContent();
        return copy;
    }
    private static long sequence(Request r) { return ((CSeqHeader)r.getHeader(CSeqHeader.NAME)).getSeqNumber(); }
    private static String tag(Response r) { return ((ToHeader)r.getHeader(ToHeader.NAME)).getTag(); }
    private static List<Integer> codes(List<Response> responses) { return responses.stream().map(Response::getStatusCode).toList(); }
    private static void await(BooleanSupplier done) throws Exception {
        long until=System.nanoTime()+Duration.ofSeconds(2).toNanos();
        while(!done.getAsBoolean() && System.nanoTime()<until) Thread.sleep(10);
        assertTrue(done.getAsBoolean());
    }
    private static final class Lease implements LabPlaybackDispatcher.MediaLease {
        final AtomicInteger starts=new AtomicInteger(),releases=new AtomicInteger();
        public CompletableFuture<Void> start() { starts.incrementAndGet(); return CompletableFuture.completedFuture(null); }
        public void release() { releases.incrementAndGet(); }
    }
}
