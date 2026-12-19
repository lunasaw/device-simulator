package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.core.GbControlHead;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import javax.sip.SipFactory;
import javax.sip.header.EventHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static io.github.lunasaw.devicesimulator.gb.GbXml.*;
import static org.mockito.Mockito.*;

/** JAIN-SIP messages enter GbService. Both ends of the transport and the media writer stay in memory. */
final class GbControlFixture implements DevicePort, AutoCloseable {
    static final String DEVICE = "34020000001320000007", A = "34020000001310000001", B = "34020000001310000002";
    static final String UNKNOWN = "34020000001310000009";
    static final Instant EPOCH = Instant.parse("2026-01-05T15:59:40Z");
    static final long SECOND = 1_000_000_000L;
    static final Set<String> passed = new HashSet<>();

    static void pass(String id, String message) {
        check(passed.add(id), "duplicate " + id);
        System.out.println("PASS\tGB-" + id + "\t" + message);
    }
    static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    static void eq(Object expected, Object actual) {
        check(Objects.equals(expected, actual), "expected " + expected + ", got " + actual);
    }
    static void closeTo(double expected, double actual) {
        check(Math.abs(expected - actual) < 1e-6, "expected " + expected + ", got " + actual);
    }
    static Element parse(String text) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(text))).getDocumentElement();
    }
    static List<Element> rows(Element node, String name) {
        var result = new ArrayList<Element>();
        var nodes = node.getElementsByTagName(name);
        for (int i = 0; i < nodes.getLength(); i++) result.add((Element) nodes.item(i));
        return result;
    }
    static String field(Element node, String name) {
        var fields = rows(node, name);
        check(!fields.isEmpty(), "missing " + name + " on " + node.getNodeName());
        return fields.get(0).getTextContent();
    }
    static double number(Element node, String name) { return Double.parseDouble(field(node, name)); }

    record Notice(String identity, String call, String local, String remote, String type, String eventId,
                  String state, String xml) {
        Element body() throws Exception { return parse(xml); }
        boolean terminal() { return state.startsWith("terminated;"); }
    }

    final GbSettings settings;
    final GbEngine engine = mock(GbEngine.class);
    final DeviceMedia media = mock(DeviceMedia.class);
    final AtomicLong now = new AtomicLong();
    final GbPlan plan;
    final GbService service;
    final GbEvents events;
    final List<Notice> notices = new CopyOnWriteArrayList<>();
    final List<Response> replies = new CopyOnWriteArrayList<>();
    final List<String> messages = new CopyOnWriteArrayList<>();
    final Queue<CompletableFuture<Boolean>> pending = new ConcurrentLinkedQueue<>();
    final Map<String, GbControlHead> heads = new HashMap<>();
    final ObjectNode data = object().put("deviceId", "D7").put("gbId", DEVICE).put("name", "江南 & 路口")
            .put("model", "模拟机-77").put("expiration", 3600).put("heartbeatInterval", 10).put("heartbeatCount", 3);
    final ObjectNode storage = object();
    final Map<String, Long> writers = new HashMap<>();
    final Map<String, List<DeviceMedia.Clip>> clips = new HashMap<>();
    final List<long[]> schedules = new ArrayList<>();
    int commands = 700, reboots, savedPresets, opens, notifyStatus = 200;
    boolean pausePages, rejectSchedule;
    ObjectNode savedBasic;

    GbControlFixture() throws Exception { this("lab", "34020000002000000001"); }

    GbControlFixture(String profile, String serverId) throws Exception {
        var deployment = new Properties();
        deployment.setProperty("gb.peer.port", "5060");
        deployment.setProperty("gb.peer.profile", profile);
        deployment.setProperty("gb.peer.serverId", serverId);
        deployment.setProperty("gb.peer.zone", "Asia/Shanghai");
        settings = new GbSettings(deployment, "peer");
        data.putObject("position").put("longitude", 120.25).put("latitude", 30.35).put("time", EPOCH.toString());
        add("C1", A);
        add("C2", B);
        when(engine.registered(DEVICE)).thenReturn(true);
        when(engine.localIp()).thenReturn("127.0.0.1");
        when(engine.sipPort()).thenReturn(5071);
        var sequence = new AtomicLong(8000);
        when(engine.serial(DEVICE)).thenAnswer(inv -> Long.toString(sequence.incrementAndGet()));
        doAnswer(inv -> { replies.add(inv.getArgument(0)); return null; })
                .when(engine).sendMessage(any(Response.class), eqPort());
        when(engine.publish(org.mockito.ArgumentMatchers.eq(DEVICE), anyString(), anyString())).thenAnswer(inv -> {
            messages.add(inv.getArgument(2));
            var future = new CompletableFuture<Boolean>();
            if (pausePages) pending.add(future); else future.complete(true);
            return future;
        });
        when(engine.notify(anyString(), anyString(), anyString(), anyString(), anyString(), any(EventHeader.class),
                anyString(), anyString())).thenAnswer(inv -> {
            EventHeader header = inv.getArgument(5);
            notices.add(new Notice(inv.getArgument(1), inv.getArgument(2), inv.getArgument(3), inv.getArgument(4),
                    header.getEventType(), header.getEventId(), inv.getArgument(6), inv.getArgument(7)));
            var result = mock(Response.class);
            when(result.getStatusCode()).thenReturn(notifyStatus);
            return CompletableFuture.completedFuture(result);
        });
        when(media.storage()).thenAnswer(inv -> storage.deepCopy());
        when(media.recording(anyString())).thenAnswer(inv -> writers.containsKey(inv.getArgument(0)));
        doAnswer(inv -> {
            String id = inv.getArgument(0);
            if ((boolean)inv.getArgument(1)) {
                if (writers.putIfAbsent(id, time()) != null) throw new IllegalStateException();
                opens++;
            } else {
                var start = writers.remove(id);
                if (start == null) throw new IllegalStateException();
                clips.computeIfAbsent(id, ignored -> new ArrayList<>())
                        .add(new DeviceMedia.Clip("clip-" + id + "-" + opens, start, time(), "manual"));
            }
            return null;
        }).when(media).record(anyString(), anyBoolean());
        when(media.query(anyString(), anyLong(), anyLong())).thenAnswer(inv -> {
            long start = inv.getArgument(1), end = inv.getArgument(2);
            return clips.getOrDefault(inv.getArgument(0), List.of()).stream()
                    .filter(c -> c.startMillis() < end && start < c.endMillis()).toList();
        });
        doAnswer(inv -> {
            if (rejectSchedule) throw new IllegalStateException();
            eq("C1", inv.<String>getArgument(0));
            schedules.add(new long[]{inv.getArgument(1), inv.getArgument(2)});
            return null;
        }).when(media).schedule(anyString(), anyLong(), anyLong());
        plan = new GbPlan(this, settings.zone, this::time);
        service = new GbService(this, settings, engine, new SingleGbMonitor(), DEVICE, plan);
        events = new GbEvents(service, now::get);
    }

    private static int eqPort() { return org.mockito.ArgumentMatchers.eq(5060); }
    long time() { return EPOCH.toEpochMilli() + now.get() / 1_000_000; }
    void advance(double seconds) {
        now.addAndGet(Math.round(seconds * SECOND));
        for (var ch : data.path("channels"))
            ((ObjectNode)ch).set("ptz", heads.get(text(ch, "channelId")).snapshot());
    }
    ObjectNode add(String local, String wire) {
        var c = data.withArray("channels").addObject().put("channelId", local).put("gbId", wire)
                .put("name", "镜头-" + local).put("online", true).put("armed", true).put("sub", "low");
        c.putArray("alarms");
        var head = new GbControlHead(c, now::get);
        heads.put(local, head);
        c.set("ptz", head.snapshot());
        return c;
    }
    ObjectNode channel(String id) { return (ObjectNode)GbCommands.channel(data, id); }
    ObjectNode alarm(String id, String type, String state, int priority) {
        ObjectNode channel = channel(id);
        var entries = channel.withArray("alarms");
        for (int i = 0; i < entries.size(); i++) {
            if (type.equals(text(entries.get(i), "type"))) { entries.remove(i); break; }
        }
        return entries.addObject().put("type", type).put("state", state).put("time", Instant.ofEpochMilli(time()).toString())
                .put("priority", priority).put("latched", true).put("eventId", UUID.randomUUID().toString());
    }
    void edge(String id, String kind) { events.changed("alarm:" + kind, text(channel(id), "channelId"), snapshot()); }
    JsonNode pose() { return channel(A).path("ptz"); }
    double axis(String name) { return pose().required(name).asDouble(); }
    @Override public ObjectNode snapshot() { return data.deepCopy(); }
    @Override public DeviceMedia media() { return media; }
    @Override public void reboot() {
        check(!replies.isEmpty() && lastReply().getStatusCode() == 200, "restart before success");
        reboots++;
        if (savedBasic != null) data.setAll(savedBasic.deepCopy());
    }
    @Override public void change(String cid, String operation, ObjectNode args) {
        if (operation.equals("basic")) {
            var normalized = GbControlHead.basic(data, args);
            data.setAll(normalized);
            savedBasic = normalized.deepCopy();
            return;
        }
        for (var item : data.path("channels")) {
            var c = (ObjectNode)item;
            String local = text(c, "channelId");
            if (cid != null && !cid.equals(local)) continue;
            switch (operation) {
                case "guard" -> c.put("armed", args.required("armed").asBoolean());
                case "reset" -> {
                    for (var e : c.path("alarms"))
                        if (!args.has("type") || args.get("type").equals(e.get("type"))) ((ObjectNode)e).put("latched", false);
                }
                case "ptz" -> {
                    var head = heads.get(local);
                    head.command(args, config -> { c.set("ptzConfig", config.deepCopy()); savedPresets++; });
                    c.set("ptz", head.snapshot());
                }
                case "plan" -> c.set("plan", args.deepCopy());
                default -> throw new AssertionError(operation);
            }
        }
    }
    @Override public void close() { service.close(); }

    Request request(String method, String uri, String call, int sequence, String localTag, String extra, String xml) throws Exception {
        String address = "sip:" + uri + "@127.0.0.1:5071";
        String wire = method + " " + address + " SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-" + call + "-" + sequence + "\r\n"
                + "From: <sip:" + settings.serverId + "@127.0.0.1:5060>;tag=remote-" + call + "\r\n"
                + "To: <" + address + ">" + (localTag == null ? "" : ";tag=" + localTag) + "\r\n"
                + "Call-ID: " + call + "\r\nCSeq: " + sequence + " " + method + "\r\n"
                + "Max-Forwards: 70\r\n" + extra + "Content-Length: 0\r\n\r\n";
        var factory = SipFactory.getInstance();
        var message = factory.createMessageFactory().createRequest(wire);
        if (xml != null) message.setContent(xml.getBytes(settings.charset),
                factory.createHeaderFactory().createContentTypeHeader("Application", "MANSCDP+xml"));
        return message;
    }

    Request message(String root, String type, String id, String sn, String fields) throws Exception {
        return request("MESSAGE", DEVICE, "cmd-" + ++commands, commands, null, "", frame(root, type, sn, id, fields));
    }
    Request subscription(String call, int seq, String localTag, int seconds, String type, String scope, String body) throws Exception {
        return request("SUBSCRIBE", DEVICE, call, seq, localTag,
                "Event: " + type + ";id=19\r\nExpires: " + seconds + "\r\n",
                body == null ? null : frame("Query", type, Integer.toString(900 + seq), scope, body));
    }
    Response lastReply() { return replies.get(replies.size() - 1); }
    Notice lastNotice() { return notices.get(notices.size() - 1); }

    void drain() throws Exception {
        var done = new CountDownLatch(1);
        check(service.submit(service.generation(), done::countDown), "dispatcher unavailable");
        check(done.await(3, TimeUnit.SECONDS), "dispatcher stalled");
    }
    void send(Request request, int code) throws Exception {
        int before = replies.size();
        service.receive(request, 5060);
        drain();
        drain(); // Finish the completion task queued by the in-memory response.
        eq(before + 1, replies.size());
        eq(code, lastReply().getStatusCode());
    }
    void finishPage(boolean accepted) throws Exception {
        check(pending.remove().complete(accepted), "duplicate batch completion");
        drain();
    }
    void subscription(Request request, int code) throws Exception {
        int before = replies.size();
        events.subscribe(request, 5060, snapshot());
        drain();
        eq(before + 1, replies.size());
        eq(code, lastReply().getStatusCode());
    }
    String subscribe(String call, int expires, String type, String scope, String extra) throws Exception {
        subscription(subscription(call, 1, null, expires, type, scope, extra), 200);
        var header = (javax.sip.header.ToHeader)lastReply().getHeader("To");
        check(header.getTag() != null, "missing local tag");
        eq(expires, lastReply().getExpires().getExpires());
        return header.getTag();
    }
    void tick(double seconds) throws Exception { advance(seconds); events.tick(now.get()); drain(); }
    ObjectNode metrics() { var out = object(); service.metrics(out); return out; }
    Element latest() throws Exception { return parse(messages.get(messages.size() - 1)); }
    String nextSn() { return Integer.toString(commands + 1); }
    Element query(String type, String id, String args) throws Exception {
        String sn = nextSn();
        int before = messages.size();
        send(message("Query", type, id, sn, args), 200);
        eq(before + 1, messages.size());
        Element row = latest();
        eq(type.equals("MobilePosition") ? "Notify" : "Response", row.getTagName());
        eq(sn, field(row, "SN"));
        eq(type, field(row, "CmdType"));
        eq(id, field(row, "DeviceID"));
        return row;
    }
    Element query(String type, String id) throws Exception { return query(type, id, ""); }
    void reject(String root, String type, String id, String args, int status) throws Exception {
        int before = messages.size();
        send(message(root, type, id, nextSn(), args), status);
        eq(before, messages.size());
    }
    void control(String command, String id, String body, boolean businessReply) throws Exception {
        int before = messages.size();
        String sn = nextSn();
        send(message("Control", command, id, sn, body), 200);
        eq(before + (businessReply ? 1 : 0), messages.size());
        if (businessReply) {
            var response = latest();
            eq("Response", response.getTagName());
            eq(command, field(response, "CmdType"));
            eq(sn, field(response, "SN"));
            eq(id, field(response, "DeviceID"));
            eq("OK", field(response, "Result"));
        }
    }
    void control(String id, String body, boolean reply) throws Exception { control("DeviceControl", id, body, reply); }
    static String ptz(int key, int x, int y, int z) {
        return tag("PTZCmd", new PTZInstructionFormat(1, (byte)key, (byte)x, (byte)y, (byte)z).toHexString());
    }
    void move(int key, int x, int y, int z) throws Exception { control(A, ptz(key, x, y, z), false); }
    void stop() throws Exception { move(0, 0, 0, 0); }
    void command(int key, int x, int y) throws Exception { move(key, x, y, 0); }
    void preset(int key, int id) throws Exception { command(key, 0, id); }
}
