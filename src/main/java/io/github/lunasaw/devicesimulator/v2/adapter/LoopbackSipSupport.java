package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import io.github.lunasaw.sip.common.utils.SipDigestUtils;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.address.SipURI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.Header;
import javax.sip.header.ProxyAuthenticateHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.header.WWWAuthenticateHeader;
import javax.sip.message.Message;
import javax.sip.message.Request;
import javax.sip.message.Response;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Shared Sip-Proxy 1.8.12 wire helpers, XXE-safe MANSCDP XML codecs, GB PTZ A.3 codecs, and RTSP client probe. */
final class LoopbackSipSupport {
    private static final Set<String> TOP_LEVEL_IDENTITY = Set.of("CmdType", "SN", "DeviceID");
    private static final Set<String> AUTH_HEADERS = Set.of("authorization", "www-authenticate",
            "proxy-authorization", "proxy-authenticate", "authentication-info", "proxy-authentication-info");

    private LoopbackSipSupport() {}

    record TxKey(String callId, long cseq, String method, String branch) {
        static TxKey of(Message msg) {
            String callId = ((CallIdHeader) msg.getHeader(CallIdHeader.NAME)).getCallId();
            CSeqHeader cs = (CSeqHeader) msg.getHeader(CSeqHeader.NAME);
            ViaHeader via = (ViaHeader) msg.getHeader(ViaHeader.NAME);
            return new TxKey(callId, cs.getSeqNumber(), cs.getMethod(), via == null ? "" : via.getBranch());
        }
    }

    record ParsedXml(String root, String cmdType, String sn, String deviceId,
                     Map<String, String> fields, List<Map<String, String>> items) {}

    /** The SDK normalizes missing Content-Length to zero. Validate actual octets before parsing. */
    static boolean completeSipDatagram(byte[] data, int len) {
        int start = 0;
        int declared = -1;
        for (int i = 1; i < len; i++) {
            if (data[i - 1] != '\r' || data[i] != '\n') continue;
            if (i - 1 == start) return declared == len - i - 1;
            String line = new String(data, start, i - 1 - start, StandardCharsets.ISO_8859_1);
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).strip();
                if ("Content-Length".equalsIgnoreCase(name) || "l".equalsIgnoreCase(name)) {
                    String value = line.substring(colon + 1).strip();
                    if (declared != -1 || !value.matches("[0-9]{1,5}")) return false;
                    declared = Integer.parseInt(value);
                }
            }
            start = i + 1;
        }
        return false;
    }

    static SIPMessage parseSip(byte[] data, int len) throws Exception {
        byte[] slice = new byte[len];
        System.arraycopy(data, 0, slice, 0, len);
        return new StringMsgParser().parseSIPMessage(slice, true, true, null);
    }

    static String normalizeTransport(String transport) {
        return "TCP".equalsIgnoreCase(transport) ? "TCP" : "UDP";
    }

    static ContactHeader createContactHeader(String user, String hostPort, String transport) throws Exception {
        ContactHeader contact = SipRequestUtils.createContactHeader(user, hostPort);
        if ("TCP".equalsIgnoreCase(transport) && contact.getAddress().getURI() instanceof SipURI uri) {
            uri.setTransportParam("tcp");
        }
        return contact;
    }

    static void applyTransport(Request req, String transport) throws Exception {
        String normalized = normalizeTransport(transport);
        ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
        if (via != null) via.setTransport(normalized);
        if ("TCP".equals(normalized)) {
            if (req.getRequestURI() instanceof SipURI ruri) ruri.setTransportParam("tcp");
            ContactHeader contact = (ContactHeader) req.getHeader(ContactHeader.NAME);
            if (contact != null && contact.getAddress().getURI() instanceof SipURI curi) {
                curi.setTransportParam("tcp");
            }
        }
    }

    static byte[] encodeSip(Message msg) {
        if (msg instanceof SIPMessage sip) {
            ViaHeader via = (ViaHeader) msg.getHeader(ViaHeader.NAME);
            String transport = via != null && via.getTransport() != null && !via.getTransport().isBlank()
                    ? via.getTransport() : "UDP";
            return sip.encodeAsBytes(transport);
        }
        return msg.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Renders a real encoded SIP message while redacting Digest auth headers (no secrets, nonces, or hashes). */
    static String redactSipMessage(Message msg) {
        if (msg == null) return "";
        String raw = new String(encodeSip(msg), StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(Math.min(raw.length(), 4096));
        boolean privateHeader = false;
        for (String line : raw.split("\\r?\\n")) {
            if (privateHeader && !line.isEmpty() && Character.isWhitespace(line.charAt(0))) continue;
            int colon = line.indexOf(':');
            privateHeader = colon > 0 && AUTH_HEADERS.contains(line.substring(0, colon).strip().toLowerCase(Locale.ROOT));
            out.append(privateHeader ? "[REDACTED]" : line).append('\n');
        }
        return LogRingBuffer.redact(out.toString().stripTrailing());
    }

    static void assignSequenceAndBranch(Request req, long seq) throws Exception {
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(seq);
        ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
        via.setBranch("z9hG4bK-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        via.setRPort();
    }

    static Header buildDigestAuthorization(Request req, Response challengeReply, String username, String password) throws Exception {
        boolean proxy = challengeReply.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED;
        WWWAuthenticateHeader ch = (WWWAuthenticateHeader) challengeReply.getHeader(
                proxy ? ProxyAuthenticateHeader.NAME : WWWAuthenticateHeader.NAME);
        if (ch == null || !"Digest".equalsIgnoreCase(ch.getScheme()) || ch.getRealm() == null || ch.getNonce() == null) {
            return null;
        }
        String alg = ch.getAlgorithm() == null ? "MD5" : ch.getAlgorithm();
        if (!"MD5".equalsIgnoreCase(alg) && !"SM3".equalsIgnoreCase(alg)) return null;
        String uri = req.getRequestURI().toString();
        String qop = selectQop(ch.getQop());
        String cnonce = qop == null ? null : UUID.randomUUID().toString().replace("-", "");
        String a1 = SipDigestUtils.digestHex(alg, username + ":" + ch.getRealm() + ":" + password);
        String a2 = SipDigestUtils.digestHex(alg, req.getMethod() + ":" + uri
                + ("auth-int".equals(qop) ? ":" + SipDigestUtils.digestHex(alg, "") : ""));
        String resp = SipDigestUtils.digestHex(alg, a1 + ":" + ch.getNonce()
                + (qop == null ? ":" : ":00000001:" + cnonce + ":" + qop + ":") + a2);
        AuthorizationHeader auth = SipRequestUtils.createAuthorizationHeader("Digest", username,
                req.getRequestURI(), ch.getRealm(), ch.getNonce(), qop, cnonce, resp);
        auth.setAlgorithm(alg);
        if (ch.getOpaque() != null) auth.setOpaque(ch.getOpaque());
        if (proxy) {
            String rendered = auth.toString().stripTrailing();
            return SipRequestUtils.createHeader("Proxy-Authorization", rendered.substring(rendered.indexOf(':') + 1).strip());
        }
        return auth;
    }

    private static String selectQop(String offered) {
        if (offered == null || offered.isBlank()) return null;
        for (String s : offered.split(",")) {
            if ("auth".equalsIgnoreCase(s.strip())) return "auth";
        }
        return null;
    }

    static String fromUser(Message msg) {
        FromHeader h = (FromHeader) msg.getHeader(FromHeader.NAME);
        if (h != null && h.getAddress().getURI() instanceof SipURI uri) return uri.getUser();
        return null;
    }

    static String toUser(Message msg) {
        ToHeader h = (ToHeader) msg.getHeader(ToHeader.NAME);
        if (h != null && h.getAddress().getURI() instanceof SipURI uri) return uri.getUser();
        return null;
    }

    static String requestUser(Request req) {
        if (req.getRequestURI() instanceof SipURI uri) return uri.getUser();
        return null;
    }

    static String callId(Message msg) {
        CallIdHeader h = (CallIdHeader) msg.getHeader(CallIdHeader.NAME);
        return h == null ? "" : h.getCallId();
    }

    static ParsedXml parseManscdpXml(byte[] raw) throws Exception {
        if (raw == null || raw.length == 0 || raw.length > 65536) {
            throw new IllegalArgumentException("Empty or oversized MANSCDP XML");
        }
        // Keep the wire bytes until the XML declaration selects GB2312, GB18030 or UTF-8.
        String markup = new String(raw, StandardCharsets.ISO_8859_1);
        if (markup.contains("<!DOCTYPE") || markup.contains("<!ENTITY")) {
            throw new IllegalArgumentException("DTD/ENTITY forbidden");
        }
        XMLInputFactory f = XMLInputFactory.newFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XMLStreamReader r = f.createXMLStreamReader(new ByteArrayInputStream(raw));
        try {
            if (r.nextTag() != XMLStreamConstants.START_ELEMENT) throw new IllegalArgumentException("Missing XML root");
            String root = r.getLocalName();
            Map<String, String> fields = new HashMap<>();
            List<Map<String, String>> items = new ArrayList<>();
            Map<String, String> currentItem = null;
            int depth = 0;
            String currentTag = null;
            StringBuilder text = new StringBuilder();
            while (r.hasNext()) {
                int ev = r.next();
                if (ev == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    currentTag = r.getLocalName();
                    text.setLength(0);
                    if ("Item".equals(currentTag)) {
                        currentItem = new HashMap<>();
                    }
                } else if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) {
                    text.append(r.getText());
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    String endTag = r.getLocalName();
                    String val = text.toString().strip();
                    if ("Item".equals(endTag) && currentItem != null) {
                        items.add(currentItem);
                        currentItem = null;
                    } else if (currentItem != null) {
                        if (!val.isEmpty()) currentItem.put(endTag, val);
                    } else if (depth == 1 && TOP_LEVEL_IDENTITY.contains(endTag)) {
                        if (val.isEmpty() || fields.putIfAbsent(endTag, val) != null) {
                            throw new IllegalArgumentException("Missing or duplicate MANSCDP identity field");
                        }
                    } else if (depth == 1 && !val.isEmpty()) {
                        fields.put(endTag, val);
                    } else if (depth == 2 && !TOP_LEVEL_IDENTITY.contains(endTag)
                            && !val.isEmpty() && !fields.containsKey(endTag)) {
                        fields.put(endTag, val);
                    }
                    depth--;
                    text.setLength(0);
                }
            }
            return new ParsedXml(root, fields.getOrDefault("CmdType", ""), fields.getOrDefault("SN", ""),
                    fields.getOrDefault("DeviceID", ""), fields, items);
        } finally {
            r.close();
        }
    }

    static String xmlEscape(String v) {
        if (v == null) return "";
        return v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String xmlTag(String name, Object val) {
        return "<" + name + ">" + xmlEscape(val == null ? "" : val.toString()) + "</" + name + ">";
    }

    static String manscdp(String root, String cmdType, String sn, String deviceId, String inner) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                + "<" + root + ">"
                + xmlTag("CmdType", cmdType)
                + xmlTag("SN", sn)
                + xmlTag("DeviceID", deviceId)
                + (inner == null ? "" : inner)
                + "</" + root + ">";
    }

    /** Encodes a DS2PtzCommand ObjectNode into a GB/T 28181 A.3 16-char hex instruction via Sip-Proxy PTZInstructionFormat. */
    static String encodeGbPtzHex(ObjectNode cmd) {
        if (!PeerProtocolGateway.supportsGbPtz(cmd)) throw new IllegalArgumentException("Unsupported GB PTZ command");
        String action = cmd.path("action").asText();
        byte code, d1 = 0, d2 = 0, d3 = 0;
        switch (action) {
            case "STOP" -> code = 0;
            case "MOVE" -> {
                double pan = cmd.path("pan").asDouble(0.0);
                double tilt = cmd.path("tilt").asDouble(0.0);
                double zoom = cmd.path("zoom").asDouble(0.0);
                int instr = 0;
                if (pan > 0) { instr |= 0x01; d1 = (byte) Math.max(1, Math.min(255, (int) Math.round(Math.abs(pan) * 255))); }
                else if (pan < 0) { instr |= 0x02; d1 = (byte) Math.max(1, Math.min(255, (int) Math.round(Math.abs(pan) * 255))); }
                if (tilt < 0) { instr |= 0x04; d2 = (byte) Math.max(1, Math.min(255, (int) Math.round(Math.abs(tilt) * 255))); }
                else if (tilt > 0) { instr |= 0x08; d2 = (byte) Math.max(1, Math.min(255, (int) Math.round(Math.abs(tilt) * 255))); }
                if (zoom > 0) { instr |= 0x10; d3 = (byte) Math.max(1, Math.min(15, (int) Math.round(Math.abs(zoom) * 15))); }
                else if (zoom < 0) { instr |= 0x20; d3 = (byte) Math.max(1, Math.min(15, (int) Math.round(Math.abs(zoom) * 15))); }
                code = (byte) instr;
            }
            case "SAVE_PRESET" -> {
                code = (byte) 0x81;
                d2 = (byte) PeerProtocolGateway.gbPresetSlot(cmd);
            }
            case "CALL_PRESET" -> {
                code = (byte) 0x82;
                d2 = (byte) PeerProtocolGateway.gbPresetSlot(cmd);
            }
            case "DELETE_PRESET" -> {
                code = (byte) 0x83;
                d2 = (byte) PeerProtocolGateway.gbPresetSlot(cmd);
            }
            default -> throw new IllegalArgumentException("Unsupported GB PTZ command");
        }
        PTZInstructionFormat fmt = new PTZInstructionFormat(1, code, d1, d2, d3);
        fmt.recalculateChecksum();
        return fmt.toHexString();
    }

    /** Decodes GB/T 28181 A.3 16-char hex PTZCmd via Sip-Proxy PTZInstructionFormat into DS2PtzCommand ObjectNode. */
    static ObjectNode decodeGbPtzHex(String hex) {
        if (hex == null || !hex.matches("[0-9a-fA-F]{16}")) {
            throw new IllegalArgumentException("Invalid GB PTZCmd hex");
        }
        PTZInstructionFormat ptz = PTZInstructionFormat.fromHexString(hex);
        if (!ptz.isValid() || ptz.getCombinationCode1() != 15 || ptz.getFullAddress() != 1) {
            throw new IllegalArgumentException("Invalid GB PTZCmd header, address or checksum");
        }
        int code = Byte.toUnsignedInt(ptz.getInstructionCode());
        int x = Byte.toUnsignedInt(ptz.getData1());
        int y = Byte.toUnsignedInt(ptz.getData2());
        int z = ptz.getData3() & 0x0F;
        if (code == 0) return StrictJson.obj().put("action", "STOP");
        if (code < 64) {
            if ((code & 0x03) == 0x03 || (code & 0x0C) == 0x0C || (code & 0x30) == 0x30) {
                throw new IllegalArgumentException("Conflicting GB PTZ directions");
            }
            double pan = ((code & 0x01) != 0 ? (x / 255.0) : (code & 0x02) != 0 ? -(x / 255.0) : 0.0);
            double tilt = ((code & 0x08) != 0 ? (y / 255.0) : (code & 0x04) != 0 ? -(y / 255.0) : 0.0);
            double zoom = ((code & 0x10) != 0 ? (z / 15.0) : (code & 0x20) != 0 ? -(z / 15.0) : 0.0);
            return StrictJson.obj().put("action", "MOVE").put("pan", pan).put("tilt", tilt).put("zoom", zoom);
        }
        if (code >= 0x81 && code <= 0x83 && y == 0) throw new IllegalArgumentException("Invalid GB preset number");
        return switch (code) {
            case 0x81 -> StrictJson.obj().put("action", "SAVE_PRESET").put("presetId", "P" + y).put("name", "Preset " + y);
            case 0x82 -> StrictJson.obj().put("action", "CALL_PRESET").put("presetId", "P" + y);
            case 0x83 -> StrictJson.obj().put("action", "DELETE_PRESET").put("presetId", "P" + y);
            default -> throw new IllegalArgumentException("Unsupported GB PTZ instruction");
        };
    }

    /** Lightweight real SDP parser for loopback INVITE/200 OK exchanges. */
    record SimpleSdp(
            String host,
            boolean hasConnectionHost,
            int port,
            int payloadType,
            long ssrc,
            boolean hasSsrc,
            String mediaType,
            String sessionName,
            String mediaProto,
            String transport,
            String direction,
            List<String> setups,
            boolean connectionNew,
            boolean rtpmapPs96,
            int bandwidthKbps
    ) {
        String singleSetup() {
            if (setups == null || setups.isEmpty()) return null;
            return setups.size() == 1 ? setups.get(0) : "CONFLICT";
        }
    }

    static SimpleSdp parseSimpleSdp(String sdp) {
        if (sdp == null || sdp.isBlank()) throw new IllegalArgumentException("Empty SDP");
        String host = null;
        boolean hasConnectionHost = false;
        int port = 0;
        int pt = -1;
        long ssrc = -1L;
        boolean hasSsrc = false;
        String mediaType = "video";
        String sessionName = "Play";
        String mediaProto = null;
        String transport = "UDP";
        String direction = null;
        List<String> setups = new ArrayList<>();
        boolean connectionNew = false;
        boolean rtpmapPs96 = false;
        int bandwidthKbps = 0;
        for (String rawLine : sdp.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.startsWith("c=IN IP4 ")) {
                host = line.substring(9).trim();
                hasConnectionHost = !host.isEmpty();
            } else if (line.startsWith("s=")) {
                sessionName = line.substring(2).trim();
            } else if (line.startsWith("b=AS:")) {
                try { bandwidthKbps = Integer.parseInt(line.substring(5).trim()); } catch (NumberFormatException ignored) {}
            } else if (line.startsWith("m=")) {
                String[] parts = line.substring(2).trim().split("\\s+");
                if (parts.length >= 4) {
                    mediaType = parts[0];
                    port = Integer.parseInt(parts[1]);
                    mediaProto = parts[2];
                    transport = mediaProto.toUpperCase(Locale.ROOT).contains("TCP") ? "TCP" : "UDP";
                    pt = Integer.parseInt(parts[3]);
                }
            } else if (line.startsWith("a=setup:")) {
                setups.add(line.substring(8).trim().toLowerCase(Locale.ROOT));
            } else if ("a=connection:new".equalsIgnoreCase(line)) {
                connectionNew = true;
            } else if ("a=sendonly".equalsIgnoreCase(line) || "a=recvonly".equalsIgnoreCase(line)
                    || "a=sendrecv".equalsIgnoreCase(line) || "a=inactive".equalsIgnoreCase(line)) {
                direction = line.substring(2).toLowerCase(Locale.ROOT);
            } else if (line.toLowerCase(Locale.ROOT).startsWith("a=rtpmap:96 ")) {
                if ("ps/90000".equalsIgnoreCase(line.substring(12).trim())) {
                    rtpmapPs96 = true;
                }
            } else if (line.startsWith("y=")) {
                String y = line.substring(2).trim();
                if (!y.isEmpty()) {
                    ssrc = Long.parseLong(y);
                    hasSsrc = true;
                }
            }
        }
        return new SimpleSdp(host, hasConnectionHost, port, pt, ssrc, hasSsrc, mediaType, sessionName,
                mediaProto, transport, direction, List.copyOf(setups), connectionNew, rtpmapPs96, bandwidthKbps);
    }

    /** Live RTSP/1.0 client connection supporting TCP interleaved or UDP RTP receive and H.264 depacketization. */
    static final class RtspClientHandle implements AutoCloseable {
        private final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;
        private final URI uri;
        private final boolean udp;
        private final DeploymentPolicy policy;
        private DatagramSocket udpRx;
        private int serverRtpPort;
        private String sessionId;
        private int cseq;
        private volatile boolean closed;

        RtspClientHandle(URI uri, boolean udp, int connectTimeoutMs, DeploymentPolicy policy) throws IOException {
            if (uri == null || !"rtsp".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                    || uri.getFragment() != null || !policy.isHostAllowed(uri.getHost())
                    || uri.getPort() == 0 || uri.getPort() > 65535) {
                throw new IOException("RTSP target denied");
            }
            this.uri = uri;
            this.udp = udp;
            this.policy = policy;
            this.socket = new Socket();
            try {
                this.socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort() < 0 ? 554 : uri.getPort()), connectTimeoutMs);
                this.socket.setSoTimeout(Math.max(500, connectTimeoutMs));
                this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                this.out = new DataOutputStream(socket.getOutputStream());
            } catch (IOException | RuntimeException failure) {
                socket.close();
                throw failure;
            }
        }

        InetSocketAddress localSocketAddress() {
            return socket.getLocalSocketAddress() instanceof InetSocketAddress isa ? isa : null;
        }

        void setupAndPlay() throws IOException {
            request("OPTIONS", uri, "");
            String sdp = request("DESCRIBE", uri, "Accept: application/sdp\r\n");
            // Only the built-in H.264 track is supported by this reader.
            int pt = SyntheticMediaCodec.H264_PAYLOAD_TYPE;
            if (sdp.lines().noneMatch(("m=video 0 RTP/AVP " + pt)::equals)
                    || sdp.lines().noneMatch(("a=rtpmap:" + pt + " H264/90000")::equalsIgnoreCase)
                    || sdp.lines().noneMatch("a=control:trackID=0"::equals)) {
                throw new UnsupportedOperationException("Unsupported RTSP video track");
            }
            URI track = URI.create(uri.toASCIIString().replaceFirst("/$", "") + "/trackID=0");
            if (udp) {
                this.udpRx = RtpSockets.bind(socket.getLocalAddress(), policy);
                int p = this.udpRx.getLocalPort();
                request("SETUP", track, "Transport: RTP/AVP/UDP;unicast;client_port=" + p + "-" + (p + 1) + "\r\n");
            } else {
                request("SETUP", track, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
            }
            request("PLAY", uri, "");
        }

        void pause() throws IOException {
            if (!closed && sessionId != null) request("PAUSE", uri, "");
        }

        void resume() throws IOException {
            if (!closed && sessionId != null) request("PLAY", uri, "");
        }

        /** Returns whether an encoded access unit is available, independent of decoder or sender status. */
        boolean receiveInto(LoopbackProtocolRegistry.SessionMediaBuffer buf, int windowMs) {
            if (windowMs <= 0 || sessionId == null) return false;
            long deadline = System.nanoTime() + windowMs * 1_000_000L;
            var depkt = new SyntheticMediaCodec.H264RtpDepacketizer();
            int accessUnits = 0;
            Integer ssrc = null;
            byte[] udpData = udp ? new byte[2048] : null;
            try {
                while (!closed && !Thread.currentThread().isInterrupted()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        buf.finishReceiveWindow();
                        break;
                    }
                    int timeout = (int) Math.min(150, (remaining + 999_999) / 1_000_000);
                    byte[] raw;
                    int length;
                    if (udp) {
                        udpRx.setSoTimeout(timeout);
                        DatagramPacket packet = new DatagramPacket(udpData, udpData.length);
                        try {
                            udpRx.receive(packet);
                        } catch (java.net.SocketTimeoutException timeoutException) {
                            continue;
                        }
                        if (packet.getPort() != serverRtpPort || !socket.getInetAddress().equals(packet.getAddress())) continue;
                        raw = udpData;
                        length = packet.getLength();
                    } else {
                        socket.setSoTimeout(timeout);
                        int lead;
                        try {
                            lead = in.read();
                        } catch (java.net.SocketTimeoutException timeoutException) {
                            continue;
                        }
                        if (lead < 0) {
                            buf.markReaderInterrupted();
                            break;
                        }
                        if (lead != '$') {
                            readRtspHeader(in, lead);
                            continue;
                        }
                        int channel = in.readUnsignedByte();
                        length = in.readUnsignedShort();
                        raw = new byte[length];
                        in.readFully(raw);
                        if (channel != 0) continue;
                    }
                    long receivedNs = System.nanoTime();
                    if (receivedNs > deadline) continue;
                    var header = SyntheticMediaCodec.parseRtpHeader(raw, length);
                    if (header == null || header.payloadType() != SyntheticMediaCodec.H264_PAYLOAD_TYPE
                            || header.payloadOffset() >= length || (ssrc != null && header.ssrc() != ssrc)) continue;
                    ssrc = header.ssrc();
                    buf.recordReceivedPacket(length, receivedNs);
                    if (buf.recordDemuxedVideo(depkt.feed(header, raw, length)) && ++accessUnits >= 2) break;
                }
            } catch (IOException ignored) {
                // A closed or truncated read is not evidence of an empty observation window.
                buf.markReaderInterrupted();
            }
            if (Thread.currentThread().isInterrupted()) buf.markReaderInterrupted();
            return accessUnits > 0;
        }

        private String request(String method, URI target, String extra) throws IOException {
            String req = method + " " + target + " RTSP/1.0\r\n"
                    + "CSeq: " + (++cseq) + "\r\n"
                    + (sessionId != null ? "Session: " + sessionId + "\r\n" : "")
                    + extra + "\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            int first = in.read();
            if (first < 0) throw new IOException("RTSP EOF");
            while (first == '$') {
                in.readUnsignedByte();
                int len = in.readUnsignedShort();
                in.skipNBytes(len);
                first = in.read();
                if (first < 0) throw new IOException("RTSP EOF");
            }
            String head = readRtspHeader(in, first);
            if (!head.startsWith("RTSP/1.0 200 ")) throw new IOException("RTSP rejected: " + head.split("\r\n")[0]);
            Map<String, String> headers = new HashMap<>();
            String[] lines = head.split("\r\n");
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx > 0) headers.put(lines[i].substring(0, idx).toLowerCase(Locale.ROOT).trim(), lines[i].substring(idx + 1).trim());
            }
            if (!Integer.toString(cseq).equals(headers.get("cseq"))) throw new IOException("Unexpected RTSP CSeq");
            if (headers.containsKey("session")) {
                String current = headers.get("session").split(";", 2)[0].trim();
                if (current.isBlank() || (sessionId != null && !sessionId.equals(current))) {
                    throw new IOException("Unexpected RTSP Session");
                }
                this.sessionId = current;
            }
            if ("SETUP".equals(method)) {
                if (sessionId == null) throw new IOException("Missing RTSP Session");
                String transport = headers.getOrDefault("transport", "").replace(" ", "").toLowerCase(Locale.ROOT);
                if (udp) {
                    if (!transport.startsWith("rtp/avp/udp;")) throw new IOException("Unexpected RTP transport");
                    for (String parameter : transport.split(";")) {
                        if (parameter.startsWith("server_port=")) {
                            serverRtpPort = Integer.parseInt(parameter.substring("server_port=".length()).split("-", 2)[0]);
                        }
                    }
                    if (serverRtpPort <= 0 || serverRtpPort > 65535) throw new IOException("Missing RTP source port");
                } else if (!transport.startsWith("rtp/avp/tcp;") || !List.of(transport.split(";")).contains("interleaved=0-1")) {
                    throw new IOException("Unexpected RTP transport");
                }
            }
            int contentLen = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            byte[] body = new byte[contentLen];
            if (contentLen > 0) in.readFully(body);
            return new String(body, StandardCharsets.US_ASCII);
        }

        private static String readRtspHeader(InputStream in, int first) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int state = 0;
            for (int b = first; b >= 0 && buf.size() < 8192; b = in.read()) {
                buf.write(b);
                state = (state << 8) | (b & 0xFF);
                if (state == 0x0D0A0D0A) return buf.toString(StandardCharsets.US_ASCII);
            }
            throw new IOException("Truncated RTSP response");
        }

        public boolean teardown() {
            if (closed) return true;
            boolean remoteConfirmed = false;
            try {
                if (sessionId != null && !socket.isClosed()) {
                    socket.setSoTimeout(500);
                    request("TEARDOWN", uri, "");
                    remoteConfirmed = true;
                }
            } catch (IOException | RuntimeException ignored) {
                remoteConfirmed = false;
            } finally {
                close();
            }
            return remoteConfirmed;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (udpRx != null && !udpRx.isClosed()) udpRx.close();
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}
