package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import org.junit.jupiter.api.Test;

import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

final class LabPlaybackNegotiationTest {
    private static final String PLATFORM = "34020000002000000001";
    private static final String DEVICE = "34020000001320000001";
    private static final String CHANNEL = "34020000001310000001";
    private static final LabPlaybackNegotiation LAB = new LabPlaybackNegotiation(PLATFORM, 15560, 15561, 21000, 21002);

    @Test void publishedSipProxyBuildsPlaybackInviteAndCorrelatedUdpPsAnswer() throws Exception {
        var invite = offer(offerSdp());
        var negotiation = LAB.negotiate(invite, DEVICE, "lab-dialog1");
        assertEquals("127.0.0.1", negotiation.destination().getAddress().getHostAddress());
        assertEquals(21000, negotiation.destination().getPort());
        assertEquals(96, negotiation.payloadType());
        assertEquals(1010000001L, negotiation.ssrc());
        assertEquals(1_760_000_008L, negotiation.stopSeconds());
        var answer = negotiation.answer();
        assertEquals(200, answer.getStatusCode());
        assertEquals(((CallIdHeader) invite.getHeader(CallIdHeader.NAME)).getCallId(),
                ((CallIdHeader) answer.getHeader(CallIdHeader.NAME)).getCallId());
        assertEquals("lab-dialog1", ((ToHeader) answer.getHeader(ToHeader.NAME)).getTag());
        assertTrue(answer.getHeader(ContactHeader.NAME).toString().contains(CHANNEL + "@127.0.0.1:15561"));
        var sdp = new String(answer.getRawContent(), StandardCharsets.US_ASCII);
        assertTrue(sdp.contains("m=video 21002 RTP/AVP 96\r\n"));
        assertTrue(sdp.contains("a=rtpmap:96 PS/90000\r\n"));
        assertTrue(sdp.contains("a=sendonly\r\n"));
        assertTrue(sdp.contains("y=1010000001\r\n"));
        assertTrue(sdp.contains("t=1760000000 1760000008\r\n"));
    }

    @Test void rejectsUnpinnedDestinationEvenWhenSipOfferUsesLabIdentity() {
        for (var invalid : new String[]{
                offerSdp().replace("c=IN IP4 127.0.0.1", "c=IN IP4 192.0.2.2"),
                offerSdp().replace("21000", "21001"),
                offerSdp().replace("a=recvonly", "c=IN IP4 127.0.0.2\r\na=recvonly"),
                offerSdp().replace("a=recvonly", "a=recvonly\r\na=rtcp:30000"),
                offerSdp().replace("RTP/AVP", "TCP/RTP/AVP"),
                offerSdp().replace("PS/90000", "MP2T/90000"),
                offerSdp().replace("1760000008", "1760003608"),
                offerSdp().replace("y=1010000001", "y=9999999999"),
                offerSdp().replace("y=1010000001", "y=1010000001\r\ny=1010000002"),
                offerSdp().replace(CHANNEL + ":0", "34020000001310000002:0"),
                offerSdp().replace("s=Playback", "s=Play")}) {
            assertThrows(IllegalArgumentException.class, () -> LAB.negotiate(offer(invalid), DEVICE, "lab-dialog1"), invalid);
        }
    }

    @Test void checksSyntheticChannelAndFixedSIPIdentityBeforeNegotiating() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> LAB.negotiate(offer(offerSdp()), "34020000001320000002", "lab-dialog1"));
        assertThrows(IllegalArgumentException.class, () -> LAB.negotiate(offer(offerSdp()), DEVICE, "unsafe\r\n"));
        var redirected = offer(offerSdp());
        var from = (FromHeader) redirected.getHeader(FromHeader.NAME);
        ((javax.sip.address.SipURI) from.getAddress().getURI()).setHost("192.0.2.45");
        assertThrows(IllegalArgumentException.class, () -> LAB.negotiate(redirected, DEVICE, "lab-dialog1"));
    }

    private static Request offer(String sdp) {
        return SipRequestBuilderFactory.createPlaybackInviteRequest(
                FromDevice.getInstance(PLATFORM, "127.0.0.1", 15560),
                ToDevice.getInstance(CHANNEL, "127.0.0.1", 15561),
                sdp, CHANNEL + ":1010000001," + PLATFORM + ":0", "isolated-playback@127.0.0.1");
    }

    private static String offerSdp() {
        return "v=0\r\no=" + PLATFORM + " 0 0 IN IP4 127.0.0.1\r\ns=Playback\r\nu=" + CHANNEL
                + ":0\r\nc=IN IP4 127.0.0.1\r\nt=1760000000 1760000008\r\n"
                + "m=video 21000 RTP/AVP 96\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\ny=1010000001\r\n";
    }
}
