package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import javax.sip.address.SipURI;
import javax.sip.header.*;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import static io.github.lunasaw.devicesimulator.gb.GbXml.*;

/** One bounded queue per binding. The transport thread never touches device state or media I/O. */
final class GbService implements AutoCloseable {
    private record Transaction(String method,String call,String branch,long seq,String fromTag,String toTag,String target,int source) {}
    private record Reply(Response response,long until) {}
    private record Command(String target,String type,String serial) {}
    private record Result(ObjectNode fields,List<String> replies,long until) {}
    private final Map<Transaction,Reply> responses=new LinkedHashMap<>();
    private final Map<Command,Result> controls=new LinkedHashMap<>();
    private final ScheduledThreadPoolExecutor queue;
    private static ScheduledThreadPoolExecutor newQueue() {
        return new ScheduledThreadPoolExecutor(1,r->{
            var thread=new Thread(r,"gb-device-commands");
            thread.setDaemon(true);
            return thread;
        });
    }
    final DevicePort device;
    final GbSettings policy;
    final GbEngine engine;
    final String id;
    final GbCommands commands;
    private final SingleGbMonitor monitor;
    private final GbEvents events;
    private final GbDialogs dialogs;
    private final AtomicLong epoch=new AtomicLong();
    private final LongAdder dropped=new LongAdder();
    private volatile long incomplete,applied;
    private int batches;
    private volatile boolean closed;

    GbService(DevicePort device,GbSettings policy,GbEngine engine,SingleGbMonitor monitor,String id,GbPlan plan) {
        this(device,policy,engine,monitor,id,plan,newQueue(),GbDialogs.RESERVATIONS);
    }

    GbService(DevicePort device,GbSettings policy,GbEngine engine,SingleGbMonitor monitor,String id,GbPlan plan,
              ScheduledThreadPoolExecutor queue,Executor reservations) {
        this.queue=queue;
        this.device=device;
        this.policy=policy;
        this.engine=engine;
        this.id=id;
        this.monitor=monitor;
        commands=new GbCommands(device,policy,plan);
        events=new GbEvents(this);
        dialogs=new GbDialogs(this,reservations);
        queue.scheduleWithFixedDelay(this::tick,200,200,TimeUnit.MILLISECONDS);
    }

    void metrics(ObjectNode view) {
        view.put("subscriptions",events.size).put("dialogs",dialogs.size).put("dropped",dropped.sum())
                .put("incompleteResponses",incomplete).put("controlsApplied",applied)
                .put("alarmAcknowledgements",events.acknowledged).put("alarmUnconfirmed",events.unconfirmed)
                .put("notifyFailures",events.failures);
    }

    void tick() { tick(System.nanoTime()); }

    void tick(long now) {
        try {
            responses.values().removeIf(v->v.until<=now);
            controls.values().removeIf(v->v.until<=now);
            if (!online()) { clear(); return; }
            dialogs.tick(now);
            events.tick(now);
        } catch (RuntimeException error) { dropped.increment(); }
    }

    private volatile boolean retired;
    void retire() { retired=true; withdraw(); }
    boolean online() { return !closed && !retired && engine.registered(id); }
    long generation() { return epoch.get(); }

    boolean submit(long capture,Runnable action) {
        if (closed || queue.getQueue().size()>=256) { dropped.increment(); return false; }
        try {
            queue.execute(() -> {
                if (capture!=epoch.get() || !online()) return;
                try { action.run(); }
                catch (RuntimeException e) { dropped.increment(); }
            });
            return true;
        } catch (RejectedExecutionException e) { return false; }
    }

    void withdraw() {
        epoch.incrementAndGet();
        if (!closed) try { queue.execute(this::clear); } catch (RejectedExecutionException ignored) {}
    }

    private void clear() {
        dialogs.clear();
        events.clear();
        responses.clear();
        controls.clear();
        batches=0;
    }

    void changed(String kind,String channel) {
        long generation=generation();
        if (!online() || "basic".equals(kind)) return;
        // The owner calls us at commit time. Preserve both edges even when a fault is cleared immediately.
        var frozen=device.snapshot();
        submit(generation,()->events.changed(kind,channel,frozen));
    }

    static String call(Request req) { return ((CallIdHeader)req.getHeader(CallIdHeader.NAME)).getCallId(); }
    static String from(Request req) { return ((FromHeader)req.getHeader(FromHeader.NAME)).getTag(); }
    static String to(Request req) { return ((ToHeader)req.getHeader(ToHeader.NAME)).getTag(); }
    static long sequence(Request req) { return ((CSeqHeader)req.getHeader(CSeqHeader.NAME)).getSeqNumber(); }
    static String target(Request req) { return ((SipURI)req.getRequestURI()).getUser(); }
    static String branch(Request req) { return ((ViaHeader)req.getHeader(ViaHeader.NAME)).getBranch(); }
    static Transaction tx(Request r,int source) {
        return new Transaction(r.getMethod(),call(r),branch(r),sequence(r),from(r),to(r),target(r),source);
    }

    void receive(Request req,int port) {
        if (!(req.getRequestURI() instanceof SipURI uri) || !(req.getHeader(ViaHeader.NAME) instanceof ViaHeader via)
                || !policy.transport.equalsIgnoreCase(via.getTransport()) || !policy.host.equals(via.getHost())
                || via.getBranch()==null || (!policy.tcp() && via.getPort()!=port)
                || !(req.getHeader(FromHeader.NAME) instanceof FromHeader origin)
                || !(origin.getAddress().getURI() instanceof SipURI sender)
                || !policy.serverId.equals(sender.getUser()) && !(Request.BYE.equals(req.getMethod()) && policy.audioSourceId.equals(sender.getUser()))
                || origin.getTag()==null || !(req.getHeader(ToHeader.NAME) instanceof ToHeader dest)
                || !(dest.getAddress().getURI() instanceof SipURI recipient)
                || uri.getUser()==null || !uri.getUser().equals(recipient.getUser())
                || !(req.getHeader(CSeqHeader.NAME) instanceof CSeqHeader seq) || !req.getMethod().equals(seq.getMethod())
                || req.getHeader(CallIdHeader.NAME)==null) return;
        if (!online() || queue.getQueue().size()>=128 || !submit(generation(),()->handle(req,port))) {
            if (!Request.ACK.equals(req.getMethod())) send(SipRequestUtils.createResponse(503,req),port);
        }
    }

    private void handle(Request req,int sender) {
        var old=responses.get(tx(req,sender));
        if (old!=null) { send(old.response,sender); return; }
        if (responses.size()>=1024 && !Set.of(Request.ACK,Request.BYE,Request.CANCEL).contains(req.getMethod())) {
            send(SipRequestUtils.createResponse(503,req),sender);
            return;
        }
        monitor.record(req.getMethod(),"request","in",null,null);
        int error;
        try {
            var snapshot=device.snapshot();
            GbCommands.channel(snapshot,target(req));
            switch(req.getMethod()) {
                case Request.MESSAGE -> message(req,sender,snapshot);
                case Request.SUBSCRIBE -> events.subscribe(req,sender,snapshot);
                case Request.INVITE,Request.CANCEL,Request.BYE,Request.ACK,Request.INFO -> dialogs.handle(req,sender,snapshot);
                default -> reply(req,sender,501);
            }
            return;
        } catch (GbCommands.Missing missing) { error=404; }
        catch (UnsupportedOperationException unsupported) { error=501; }
        catch (IllegalStateException busy) { error=480; }
        catch (Exception malformed) { error=Request.INVITE.equals(req.getMethod())?488:400; }
        if (!Request.ACK.equals(req.getMethod()) && !responses.containsKey(tx(req,sender))) reply(req,sender,error);
    }

    static void route(Request req,GbXml q,JsonNode dev) {
        GbCommands.channel(dev,q.target());
        if (!target(req).equals(text(dev,"gbId")) && !target(req).equals(q.target())) throw new GbCommands.Missing();
    }

    private void message(Request req,int sender,ObjectNode snapshot) throws Exception {
        GbXml q=GbXml.read(req,policy.charset);
        route(req,q,snapshot);
        if (batches>=16 && "Query".equals(q.root())) throw new IllegalStateException();
        List<String> replies;
        boolean restart=false;
        switch (q.root()) {
            case "Query" -> {
                if ("AlarmHistory".equals(q.command())) {
                    if (policy.history==null) throw new UnsupportedOperationException();
                    replies=policy.history.query(new String(req.getRawContent(),policy.charset),id);
                } else replies=commands.query(q,snapshot);
            }
            case "Control","Notify" -> {
                Command key=new Command(q.target(),q.command(),q.sn());
                var prior=controls.get(key);
                if (prior!=null) {
                    if (!prior.fields.equals(q.fields())) throw invalid();
                    replies=prior.replies;
                } else {
                    if (controls.size()>=256) throw new IllegalStateException();
                    if ("Notify".equals(q.root())) {
                        if (!"Broadcast".equals(q.command())) throw new UnsupportedOperationException();
                        dialogs.broadcast(q,snapshot);
                        replies=List.of();
                    } else {
                        boolean response=commands.control(q,snapshot);
                        restart=q.fields().has("TeleBoot");
                        replies=response?List.of(q.response(tag("Result","OK"))):List.of();
                    }
                    controls.put(key,new Result(q.fields(),replies,System.nanoTime()+TimeUnit.SECONDS.toNanos(32)));
                    applied++;
                }
            }
            case "Response" -> { events.acknowledge(q); replies=List.of(); }
            default -> throw new UnsupportedOperationException();
        }
        for (String xml:replies) if (!policy.charset.newEncoder().canEncode(xml)
                || xml.getBytes(policy.charset).length>14000) throw invalid();
        reply(req,sender,200);
        if (restart) device.reboot();
        else if (!replies.isEmpty()) {
            batches++;
            batch(q.command(),replies,0,generation(),System.nanoTime()+TimeUnit.SECONDS.toNanos(12));
        }
    }

    private void batch(String command,List<String> pages,int index,long capture,long deadline) {
        if (index>=pages.size()) { batches--; return; }
        if (System.nanoTime()>=deadline) { incomplete++; batches--; return; }
        engine.publish(id,command,pages.get(index)).whenComplete((ok,error)->submit(capture,()->{
            if (Boolean.TRUE.equals(ok)) batch(command,pages,index+1,capture,deadline);
            else { incomplete++; batches--; }
        }));
    }

    void reply(Request request,int sender,int code) {
        reply(request,sender,SipRequestUtils.createResponse(code,request));
    }

    void reply(Request request,int sender,Response response) {
        if (closed) return;
        if (responses.size()<1100 || responses.containsKey(tx(request,sender)))
            responses.put(tx(request,sender),new Reply(response,System.nanoTime()+TimeUnit.SECONDS.toNanos(32)));
        send(response,sender);
        if (response.getStatusCode()>=200) monitor.record(request.getMethod(),"transaction","reply",response.getStatusCode(),null);
    }

    void send(Response response,int port) {
        if (closed) return;
        try { engine.sendMessage(response,port); }
        catch (IOException e) { dropped.increment(); }
    }

    @Override public void close() {
        closed=true;
        epoch.incrementAndGet();
        queue.shutdownNow();
        dialogs.close();
    }
}
