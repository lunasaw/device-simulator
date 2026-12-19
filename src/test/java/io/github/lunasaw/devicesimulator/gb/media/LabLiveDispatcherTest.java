package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.sequence.GenerateSequenceImpl;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sip.header.CSeqHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

class LabLiveDispatcherTest {
    private static final String PEER="34020000002000000001", DEVICE="34020000001320000001",
            CHANNEL="34020000001310000001", HOST="127.0.0.1";
    private final LinkedBlockingQueue<Response> replies=new LinkedBlockingQueue<>();
    private final LabLiveDispatcher dispatcher=new LabLiveDispatcher(PEER,15060,15061,
            new LabLiveDispatcher.Configuration(new RtpReceiverPolicy(31000,31000,false),16000,
                spec->CompletableFuture.completedFuture(lease=new Sender())),
            DEVICE::equals,replies::add);
    private Sender lease;

    @AfterEach void close() { dispatcher.close(); }

    @Test void endAndFailureReleaseImmediatelyAndLateByeDoesNotStopReplacement() throws Exception {
        var first=start();
        var ended=lease;
        ended.done.complete(null);
        assertTrue(ended.released);
        var second=start();
        dispatcher.handle(first);
        reply(200);
        assertFalse(lease.released);
        var failed=lease;
        failed.done.completeExceptionally(new IOException("send failed"));
        assertTrue(failed.released);
        var third=start();
        dispatcher.handle(second);
        reply(200);
        assertFalse(lease.released);
        dispatcher.handle(third);
        reply(200);
        assertTrue(lease.released);
    }

    @Test void inviteStillStartsWhenSdkSequenceWrapsToZero() throws Exception {
        try (var clockSequence=mockStatic(GenerateSequenceImpl.class)) {
            clockSequence.when(GenerateSequenceImpl::getSequence).thenReturn(0L);
            var bye=start();
            dispatcher.handle(bye);
            reply(200);
            assertTrue(lease.released);
        }
    }

    @Test void repeatedPlayRemainsAvailableBeyondHistoryCapacity() throws Exception {
        for(int n=0;n<40;n++) {
            var bye=start();
            dispatcher.handle(bye);
            reply(200);
            assertTrue(lease.released);
            assertFalse(dispatcher.playing());
            dispatcher.handle(bye);
            reply(200);
        }
    }

    @Test void onlyOneActiveDialogAndWithdrawFencesTheOldSender() throws Exception {
        var oldBye=start();
        dispatcher.handle(invite());
        reply(503);
        var old=lease;
        dispatcher.withdraw(DEVICE);
        assertTrue(old.released);
        start();
        old.done.complete(null);
        dispatcher.handle(oldBye);
        reply(200);
        assertFalse(lease.released);
    }

    private Request start() throws Exception {
        var request=invite();
        dispatcher.handle((Request)request.clone());
        reply(100);
        var tag=((ToHeader)reply(200).getHeader(ToHeader.NAME)).getTag();
        assertFalse(lease.started);
        assertFalse(dispatcher.playing());
        request.removeContent();
        ((ToHeader)request.getHeader(ToHeader.NAME)).setTag(tag);
        var sequence=(CSeqHeader)request.getHeader(CSeqHeader.NAME);
        sequence.setMethod(Request.ACK);
        request.setMethod(Request.ACK);
        dispatcher.handle((Request)request.clone());
        assertTrue(lease.started);
        assertTrue(dispatcher.playing());
        sequence.setSeqNumber(sequence.getSeqNumber()+1);
        sequence.setMethod(Request.BYE);
        request.setMethod(Request.BYE);
        return request;
    }

    private Request invite() throws Exception {
        var sdp="v=0\r\no="+PEER+" 0 0 IN IP4 "+HOST+"\r\ns=Play\r\nc=IN IP4 "+HOST+"\r\nt=0 0\r\n"
                +"m=video 31000 RTP/AVP 96\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\ny=0010000001\r\n";
        var request=SipRequestBuilderFactory.createInviteRequest(FromDevice.getInstance(PEER,HOST,15060),
                ToDevice.getInstance(CHANNEL,HOST,15061),sdp,CHANNEL+":10000001,"+PEER+":0",
                UUID.randomUUID()+"@localhost");
        ((CSeqHeader)request.getHeader(CSeqHeader.NAME)).setSeqNumber(1);
        ((ViaHeader)request.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-"+UUID.randomUUID());
        return request;
    }

    private Response reply(int expected) throws Exception {
        var response=replies.poll(1,TimeUnit.SECONDS);
        assertNotNull(response);
        assertEquals(expected,response.getStatusCode());
        return response;
    }

    private static final class Sender implements LabLiveDispatcher.MediaLease {
        final CompletableFuture<Void> done=new CompletableFuture<>();
        boolean started,released;
        public CompletableFuture<Void> start() { started=true; return done; }
        public void release() { released=true; }
    }
}
