package io.github.lunasaw.devicesimulator.gb.media;

import gov.nist.javax.sdp.SessionDescriptionImpl;
import gov.nist.javax.sdp.fields.TimeField;
import gov.nist.javax.sdp.fields.URIField;
import io.github.lunasaw.gb28181.common.entity.enums.InviteSessionNameEnum;
import io.github.lunasaw.gb28181.common.entity.sdp.TransportEnum;
import io.github.lunasaw.gb28181.common.sdp.FFieldParser;
import io.github.lunasaw.gb28181.common.sdp.Gb28181SdpParser;
import io.github.lunasaw.gb28181.common.sdp.Gb28181SemanticInterpreter;
import io.github.lunasaw.gb28181.common.sdp.YFieldParser;
import io.github.lunasaw.sip.common.sdp.Rfc4566SdpParser;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sdp.Attribute;
import javax.sdp.Connection;
import javax.sdp.MediaDescription;
import javax.sdp.SdpException;
import javax.sdp.SdpFactory;
import javax.sdp.TimeDescription;
import javax.sip.address.SipURI;
import javax.sip.header.CSeqHeader;
import javax.sip.header.ContentTypeHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Vector;

/**
 * In-memory proof of published Sip-Proxy GB playback offer/answer capability.
 * Not installed as a packet handler and not a media sender. A real caller
 * must authenticate the fixed signaling peer on receive, authorize the
 * already registered device, bind the synthetic media source, and own the
 * ACK/BYE/CANCEL dialog state before sending the produced SIP answer.
 */
public final class LabPlaybackNegotiation {
    private static final String LOOPBACK = "127.0.0.1";
    private static final int PS_PAYLOAD = 96;
    private static final int MAX_SDP_BYTES = 4096;
    private static final long DEFAULT_MAX_PLAY_SECONDS = 30;
    private static final Gb28181SdpParser PARSER = new Gb28181SdpParser(new Rfc4566SdpParser(),
            List.of(new YFieldParser(),new FFieldParser()),new Gb28181SemanticInterpreter());

    private final String platform;
    private final int peerSipPort;
    private final int deviceSipPort;
    private final int peerRtpPort;
    private final int deviceRtpPort;
    private final long maxPlaySeconds;

    public LabPlaybackNegotiation(String platform, int peerSipPort, int deviceSipPort, int peerRtpPort, int deviceRtpPort) {
        this(platform,peerSipPort,deviceSipPort,peerRtpPort,deviceRtpPort,DEFAULT_MAX_PLAY_SECONDS);
    }

    LabPlaybackNegotiation(String platform,int peerSipPort,int deviceSipPort,int peerRtpPort,int deviceRtpPort,long maxPlaySeconds) {
        if (platform == null || !platform.matches("[0-9]{20}")) throw rejected();
        var ports = List.of(peerSipPort,deviceSipPort,peerRtpPort,deviceRtpPort);
        if (new HashSet<>(ports).size()!=ports.size() || ports.stream().anyMatch(p->p<1024 || p>65535))
            throw rejected();
        this.platform=platform;
        this.peerSipPort=peerSipPort;
        this.deviceSipPort=deviceSipPort;
        this.peerRtpPort=peerRtpPort;
        this.deviceRtpPort=deviceRtpPort;
        if(maxPlaySeconds!=DEFAULT_MAX_PLAY_SECONDS && maxPlaySeconds!=LocalPsFixtureProvider.SCALE_FIXTURE_SECONDS)
            throw rejected();
        this.maxPlaySeconds=maxPlaySeconds;
    }

    public record OfferAnswer(Response answer, InetSocketAddress destination, int payloadType, long ssrc,
                              long startSeconds, long stopSeconds) { }

    public OfferAnswer negotiate(Request request,String registeredDevice,String localDialogTag) {
        if (registeredDevice==null || !registeredDevice.matches("[0-9]{10}132[0-9]{7}")
                || localDialogTag==null || !localDialogTag.matches("[A-Za-z0-9._-]{8,48}")) throw rejected();
        var channel=registeredDevice.substring(0,10)+"131"+registeredDevice.substring(13);
        validateEnvelope(request,channel);
        String raw=body(request);

        var wireSsrc=raw.lines().map(String::strip).filter(line->line.startsWith("y=")).toList();
        if(wireSsrc.size()!=1 || !wireSsrc.get(0).matches("y=1[0-9]{9}")) throw rejected();
        var connections=raw.lines().map(String::strip).filter(line->line.startsWith("c=")).toList();
        if(connections.isEmpty() || connections.size()>2 || connections.stream().anyMatch(
                line->!"c=IN IP4 127.0.0.1".equals(line))) throw rejected();

        try {
            var offer=PARSER.parse(raw,StandardCharsets.US_ASCII);
            if(offer.getSessionType()!=InviteSessionNameEnum.PLAY_BACK || offer.getTransport()!=TransportEnum.UDP
                    || !LOOPBACK.equals(offer.getAddress()) || !Integer.valueOf(peerRtpPort).equals(offer.getPort())
                    || offer.getSsrc()==null || !wireSsrc.get(0).substring(2).equals(offer.getSsrc())) throw rejected();
            long ssrc=Long.parseLong(offer.getSsrc());
            if(ssrc>0xffff_ffffL) throw rejected();
            var base=offer.getBaseSdb();
            if(!(base.getURI() instanceof URIField uri) || !(channel+":0").equals(uri.getURI())
                    || !fixedConnection(base.getConnection()) || base.getKey()!=null || !noAttrs(base.getAttributes(false)))
                throw rejected();

            var mediaList=base.getMediaDescriptions(false);
            if(mediaList==null || mediaList.size()!=1 || !(mediaList.get(0) instanceof MediaDescription media)
                    || !"video".equals(media.getMedia().getMediaType()) || !"RTP/AVP".equals(media.getMedia().getProtocol())
                    || media.getMedia().getPortCount()>1 || media.getKey()!=null
                    || !List.of(Integer.toString(PS_PAYLOAD)).equals(media.getMedia().getMediaFormats(false))
                    || (media.getConnection()!=null && !fixedConnection(media.getConnection()))) throw rejected();
            validateMediaAttributes(media);

            var times=base.getTimeDescriptions(false);
            if(times==null || times.size()!=1 || !(times.get(0) instanceof TimeDescription value)
                    || !noAttrs(value.getRepeatTimes(false)) || !(value.getTime() instanceof TimeField time))
                throw rejected();
            long start=time.getStartTime(),stop=time.getStopTime();
            if(start<=0 || stop<=start || stop-start>maxPlaySeconds) throw rejected();

            String sdp=answerSdp(channel,start,stop,offer.getSsrc());
            var response=SipRequestUtils.createResponse(Response.OK,request);
            ((ToHeader)response.getHeader(ToHeader.NAME)).setTag(localDialogTag);
            response.addHeader(SipRequestUtils.createContactHeader(channel,LOOPBACK+":"+deviceSipPort));
            response.setContent(sdp,SipRequestUtils.createContentTypeHeader("application","sdp"));
            // Destination is reconstructed from the preconfigured port; never propagated from SDP text.
            return new OfferAnswer(response,new InetSocketAddress(LOOPBACK,peerRtpPort),PS_PAYLOAD,ssrc,start,stop);
        } catch (SdpException | java.text.ParseException e) {
            throw rejected();
        }
    }

    private void validateEnvelope(Request request,String channel) {
        if(request==null || !Request.INVITE.equals(request.getMethod())
                || !(request.getHeader(CSeqHeader.NAME) instanceof CSeqHeader seq) || !Request.INVITE.equals(seq.getMethod())
                || !(request.getHeader(FromHeader.NAME) instanceof FromHeader from)
                || !(request.getHeader(ToHeader.NAME) instanceof ToHeader to) || to.getTag()!=null
                || !endpoint(from.getAddress().getURI(),platform,peerSipPort)
                || !endpoint(to.getAddress().getURI(),channel,deviceSipPort)
                || !endpoint(request.getRequestURI(),channel,deviceSipPort)
                || !(request.getHeader(ViaHeader.NAME) instanceof ViaHeader via) || !"UDP".equals(via.getTransport())
                || !LOOPBACK.equals(via.getHost()) || via.getPort()!=peerSipPort) throw rejected();
    }

    private static boolean endpoint(javax.sip.address.URI address,String user,int port) {
        return address instanceof SipURI sip && !sip.isSecure() && user.equals(sip.getUser())
                && LOOPBACK.equals(sip.getHost()) && port==sip.getPort();
    }

    private static String body(Request request) {
        var raw=request.getRawContent();
        if(!(request.getHeader(ContentTypeHeader.NAME) instanceof ContentTypeHeader type)
                || !"application".equalsIgnoreCase(type.getContentType()) || !"sdp".equalsIgnoreCase(type.getContentSubType())
                || raw==null || raw.length==0 || raw.length>MAX_SDP_BYTES) throw rejected();
        for(byte b:raw) if(b!='\r' && b!='\n' && b!='\t' && (b<32 || b>126)) throw rejected();
        return new String(raw,StandardCharsets.US_ASCII);
    }

    private static boolean fixedConnection(Connection connection) throws SdpException {
        return connection!=null && "IN".equals(connection.getNetworkType()) && "IP4".equals(connection.getAddressType())
                && LOOPBACK.equals(connection.getAddress());
    }

    private static boolean noAttrs(Vector<?> attrs) {
        return attrs==null || attrs.isEmpty();
    }

    private static void validateMediaAttributes(MediaDescription media) throws SdpException {
        Set<String> seen=new HashSet<>();
        var attrs=media.getAttributes(false);
        if(attrs==null) throw rejected();
        for(var element:attrs) {
            if(!(element instanceof Attribute attr) || !seen.add(attr.getName())) throw rejected();
            switch(attr.getName()) {
                case "recvonly" -> { if(attr.hasValue()) throw rejected(); }
                case "rtpmap" -> { if(!"96 PS/90000".equalsIgnoreCase(attr.getValue())) throw rejected(); }
                default -> throw rejected();
            }
        }
        if(!seen.equals(Set.of("recvonly","rtpmap"))) throw rejected();
    }

    private String answerSdp(String channel,long start,long stop,String ssrc) throws SdpException {
        var factory=SdpFactory.getInstance();
        // The convenience factory resolves the OS hostname before assigning its default origin.
        // This isolated loopback answer already has an explicit origin and must never depend on DNS.
        var answer=new SessionDescriptionImpl();
        answer.setVersion(factory.createVersion(0));
        answer.setOrigin(factory.createOrigin(channel,0,0,"IN","IP4",LOOPBACK));
        answer.setSessionName(factory.createSessionName("Playback"));
        var uri=new URIField();
        uri.setURI(channel+":0");
        answer.setURI(uri);
        answer.setConnection(factory.createConnection("IN","IP4",LOOPBACK));
        var time=new TimeField();
        time.setStartTime(start);
        time.setStopTime(stop);
        answer.setTimeDescriptions(new Vector<>(List.of(factory.createTimeDescription(time))));
        var media=factory.createMediaDescription("video",deviceRtpPort,1,"RTP/AVP",new int[]{PS_PAYLOAD});
        media.setAttribute("sendonly",null);
        media.setAttribute("rtpmap","96 PS/90000");
        answer.setMediaDescriptions(new Vector<>(List.of(media)));
        // JAIN-SDP encodes RFC fields; GB's validated y= extension is not in its writer.
        return answer+"y="+ssrc+"\r\n";
    }

    private static IllegalArgumentException rejected() {
        return new IllegalArgumentException("Not an admissible fixed-loopback GB playback offer");
    }
}
