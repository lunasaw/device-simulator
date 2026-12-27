package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import javax.sip.header.CSeqHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Reverse audio leg initiated by the notified camera, on its existing registration. */
final class GbBroadcastDialog {
    private GbBroadcastDialog() {}

    static Request invite(FromDevice camera, ToDevice upper, String channel, String transport,
                          String mediaIp, int port, long ssrc, long seq) throws Exception {
        String wireSsrc = String.format(java.util.Locale.ROOT, "%010d", ssrc);
        String body = "v=0\r\no=" + channel + " 0 0 IN IP4 " + mediaIp
                + "\r\ns=Broadcast\r\nc=IN IP4 " + mediaIp + "\r\nt=0 0\r\nm=audio " + port
                + " RTP/AVP 8\r\na=recvonly\r\na=rtpmap:8 PCMA/8000\r\ny=" + wireSsrc + "\r\n";
        String id = UUID.randomUUID().toString().replace("-", "") + "@" + mediaIp;
        Request invite = SipRequestBuilderFactory.createInviteRequest(camera, upper, body,
                upper.getUserId() + ":" + wireSsrc + "," + channel + ":0", id);
        LoopbackSipSupport.assignSequenceAndBranch(invite, seq);
        LoopbackSipSupport.applyTransport(invite, transport);
        return invite;
    }

    static Request ack(Request invite, Response response) throws Exception {
        Request ack = (Request) invite.clone();
        ack.setMethod(Request.ACK);
        ((CSeqHeader) ack.getHeader(CSeqHeader.NAME)).setMethod(Request.ACK);
        ack.setHeader((ToHeader) response.getHeader(ToHeader.NAME).clone());
        if (response.getStatusCode() < 300) {
            ((ViaHeader) ack.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-" + UUID.randomUUID());
        }
        ack.removeContent();
        return ack;
    }

    static boolean pcma(LoopbackSipSupport.SimpleSdp sdp, String body) {
        return "audio".equalsIgnoreCase(sdp.mediaType()) && "RTP/AVP".equalsIgnoreCase(sdp.mediaProto())
                && sdp.payloadType() == SyntheticMediaCodec.PCMA_PAYLOAD_TYPE && !"inactive".equals(sdp.direction())
                && body.lines().map(String::trim).noneMatch(l -> l.startsWith("a=rtpmap:8 ")
                    && !"a=rtpmap:8 PCMA/8000".equalsIgnoreCase(l)
                    && !"a=rtpmap:8 PCMA/8000/1".equalsIgnoreCase(l));
    }

    static LoopbackSipSupport.SimpleSdp answer(Response reply, String expectedHost, long ssrc) {
        if (reply.getStatusCode() != 200 || reply.getRawContent() == null) return null;
        String body = new String(reply.getRawContent(), StandardCharsets.US_ASCII);
        var sdp = LoopbackSipSupport.parseSimpleSdp(body);
        if (!pcma(sdp, body) || !sdp.hasConnectionHost() || !expectedHost.equals(sdp.host())
                || sdp.port() < 1 || sdp.port() > 65535 || "recvonly".equals(sdp.direction())
                || (sdp.hasSsrc() && sdp.ssrc() != ssrc)) return null;
        return sdp;
    }
}
