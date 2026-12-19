package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;

/** Local control boundary. Protocol operations (invite, PTZ, playback, etc.) have no HTTP shortcut. */
public final class DeviceManager implements AutoCloseable {
    private final Devices db;
    private final VirtualDevice.Adapters adapters;
    private final Map<String,VirtualDevice> devices=new ConcurrentSkipListMap<>();
    private final ScheduledThreadPoolExecutor timers=new ScheduledThreadPoolExecutor(4);
    private final ExecutorService workers=Executors.newFixedThreadPool(8);
    private final Semaphore batch=new Semaphore(1);
    private final AtomicLong sequence=new AtomicLong();
    private final ReentrantReadWriteLock gate=new ReentrantReadWriteLock(true);
    private final AtomicBoolean closing=new AtomicBoolean();
    private volatile Batch progress;
    private static final class Batch {
        final String id=UUID.randomUUID().toString();
        final String action;
        final int target;
        final AtomicInteger done=new AtomicInteger();
        volatile boolean cancelled;
        Batch(String action,int target) { this.action=action; this.target=target; }
        ObjectNode view() {
            return obj().put("batchId",id).put("action",action).put("target",target)
                    .put("completed",done.get()).put("cancelled",cancelled);
        }
    }
    public final String runId=UUID.randomUUID().toString();

    public DeviceManager(Properties config,Path state,boolean check) throws IOException {
        this(new Devices(config,state,check),new VirtualDevice.Adapters());
    }
    DeviceManager(Devices db,VirtualDevice.Adapters adapters) throws IOException {
        this.db=db;
        this.adapters=adapters;
        timers.setRemoveOnCancelPolicy(true);
        try {
            for(JsonNode spec:db.all()) install((ObjectNode)spec);
            for(String id:Devices.split(db.props.getProperty("autoStart",""))) device(id);
        } catch(RuntimeException e) { db.close(); throw e; }
    }
    private void install(ObjectNode spec) {
        VirtualDevice d=new VirtualDevice(db,spec,timers,adapters);
        devices.put(d.id,d);
    }
    public void autoStart() {
        for(String id:Devices.split(db.props.getProperty("autoStart",""))) device(id).lifecycle("start");
    }
    public ObjectNode envelope(String action,boolean ok) {
        return obj().put("version",1).put("action",action).put("runId",runId).put("ok",ok).put("at",Instant.now().toString());
    }
    private VirtualDevice device(String id) {
        VirtualDevice d=devices.get(id);
        if(d==null) throw new Problem(404,"unknown deviceId");
        return d;
    }
    private synchronized List<String> create(List<ObjectNode> incoming) {
        List<ObjectNode> specs=new ArrayList<>();
        List<String> ids=new ArrayList<>();
        for(ObjectNode item:incoming) {
            fields(item,Devices.DEVICE);
            for(JsonNode ch:item.path("channels")) fields(ch,"channelId name gbId main sub");
            ObjectNode spec=Devices.normalize(item);
            String key=id(spec,"deviceId");
            conflict(!devices.containsKey(key)&&!ids.contains(key),"duplicate deviceId");
            ids.add(key); specs.add(spec);
        }
        db.change(specs,null);
        specs.forEach(this::install);
        return ids;
    }
    private void execute(VirtualDevice target,String action) {
        target.lifecycle(action);
        if(action.equals("delete")) devices.remove(target.id,target);
    }

    public byte[] snapshotJpeg(ObjectNode args) {
        gate.readLock().lock();
        try {
            conflict(!closing.get(),"shutting down");
            return device(id(args,"deviceId")).jpeg(args);
        } finally { gate.readLock().unlock(); }
    }
    public ObjectNode request(String operation,ObjectNode a) {
        if(operation.equals("shutdown")) {
            fields(a,"runId");
            if(!runId.equals(string(a,"runId"))) throw new Problem(403,"stale instance");
            return shutdown();
        }
        gate.readLock().lock();
        try {
            conflict(!closing.get(),"shutting down");
            ObjectNode result=envelope(operation,true);
            List<String> ids;
            switch(operation) {
                case "status","metrics" -> {
                    fields(a,"deviceId channelId sessionId protocol");
                    ids=a.has("deviceId")?List.of(id(a,"deviceId")):List.copyOf(devices.keySet());
                    return snapshot(result,ids,a);
                }
                case "devices" -> ids=create(List.of(a));
                case "batch" -> {
                    if("cancel".equals(a.path("action").asText())) {
                        fields(a,"action batchId");
                        String id=string(a,"batchId");
                        Batch task=progress;
                        conflict(task!=null && task.id.equals(id),"unknown or finished batch");
                        task.cancelled=true;
                        result.set("cancellation",task.view());
                        return snapshot(result,List.of(),obj());
                    }
                    conflict(batch.tryAcquire(),"batch busy");
                    try { ids=bulk(a,result); } finally { batch.release(); progress=null; }
                }
                default -> {
                    VirtualDevice d=device(id(a,"deviceId"));
                    ids=List.of(d.id);
                    switch(operation) {
                        case "configure" -> {
                            fields(a,Devices.DEVICE+" "+Devices.BASIC+" disableGb disableOnvif");
                            require(a.size()>1,"empty patch");
                            d.configure(a);
                        }
                        case "delete" -> { fields(a,"deviceId"); execute(d,"delete"); ids=List.of(); }
                        case "lifecycle" -> {
                            fields(a,"deviceId action");
                            execute(d,choice(a,"action","start","stop","restart","register","unregister"));
                        }
                        default -> d.apply(operation,a,result);
                    }
                }
            }
            return snapshot(result,ids,obj());
        } finally { gate.readLock().unlock(); }
    }
    private static String wire(ObjectNode a,String key,int i) {
        String base=string(a,key);
        require(base.matches("[0-9]{20}"),key);
        return String.format(Locale.ROOT,"%020d",new BigInteger(base).add(BigInteger.valueOf(i)));
    }
    private List<String> bulk(ObjectNode a,ObjectNode result) {
        String action=choice(a,"action","create","delete","start","stop","restart","register","unregister");
        ArrayNode rows=result.putArray("results");
        if(action.equals("create")) {
            fields(a,"action prefix count gbCount gbPercent onvifCount gbStart channelStart gbTarget onvifTarget");
            int count=(int)number(a,"count",1,128);
            require(!a.has("gbCount")||!a.has("gbPercent"),"ambiguous GB count");
            int gb=integer(a,"gbCount",0,count,Math.round(count*integer(a,"gbPercent",0,100,0)/100f));
            int onvif=integer(a,"onvifCount",0,count,a.has("gbPercent")?count-gb:0);
            List<ObjectNode> specs=new ArrayList<>();
            for(int i=0;i<count;i++) {
                ObjectNode d=obj().put("deviceId",id(a,"prefix")+(i+1));
                if(i<gb) {
                    d.put("gbId",wire(a,"gbStart",i)).put("gbTarget",id(a,"gbTarget"));
                    d.putArray("channels").addObject().put("channelId","C1").put("gbId",wire(a,"channelStart",i));
                }
                if(i>=count-onvif) d.put("onvifTarget",id(a,"onvifTarget"));
                specs.add(d);
            }
            List<String> ids=create(specs);
            ids.forEach(k->rows.addObject().put("deviceId",k).put("ok",true));
            return ids;
        }
        fields(a,"action deviceIds all rate concurrency");
        require(flag(a,"all")!=a.has("deviceIds"),"deviceIds or all");
        Set<String> ids=new LinkedHashSet<>();
        if(flag(a,"all")) ids.addAll(devices.keySet());
        else {
            require(a.get("deviceIds").isArray(),"deviceIds");
            for(JsonNode item:a.get("deviceIds")) require(item.isTextual() && item.asText().matches("[A-Za-z0-9_-]{1,48}") && ids.add(item.asText()),"deviceIds");
        }
        require(!ids.isEmpty() && ids.size()<=128,"batch size");
        int rate=integer(a,"rate",1,100,10),limit=integer(a,"concurrency",1,8,2);
        Semaphore window=new Semaphore(limit);
        List<Future<ObjectNode>> tasks=new ArrayList<>();
        Batch task=new Batch(action,ids.size());
        progress=task;
        result.put("batchId",task.id);
        for(String id:ids) {
            window.acquireUninterruptibly();
            tasks.add(workers.submit(()->{
                ObjectNode row=obj().put("deviceId",id);
                try {
                    conflict(!closing.get(),"shutdown requested");
                    conflict(!task.cancelled,"cancelled");
                    execute(device(id),action);
                    return row.put("ok",true);
                } catch(RuntimeException e) {
                    return row.put("ok",false).put("reason",e instanceof Problem?e.getMessage():"operation rejected");
                } finally {
                    task.done.incrementAndGet();
                    window.release();
                }
            }));
            if(!task.cancelled && !closing.get() && tasks.size()<ids.size()) java.util.concurrent.locks.LockSupport.parkNanos(1_000_000_000L/rate);
        }
        for(var future:tasks) try {
            ObjectNode row=future.get(); rows.add(row);
            if(!row.path("ok").asBoolean()) result.put("ok",false).put("reason","batch incomplete");
        } catch(ExecutionException | InterruptedException ex) { throw new Problem(409,"batch interrupted"); }
        return ids.stream().filter(devices::containsKey).toList();
    }
    private ObjectNode snapshot(ObjectNode out,List<String> ids,ObjectNode a) {
        ArrayNode list=out.putArray("devices");
        String protocol=a.has("protocol")?choice(a,"protocol","gb","onvif"):null;
        String channel=a.has("channelId")?id(a,"channelId"):null;
        String session=a.has("sessionId")?string(a,"sessionId"):null;
        for(String id:ids) {
            ObjectNode d=device(id).snapshot();
            if(protocol!=null && !d.has(protocol+"Target")) continue;
            if(channel!=null) {
                ArrayNode channels=d.withArray("channels");
                for(int i=channels.size()-1;i>=0;i--) if(!channel.equals(channels.get(i).path("channelId").asText())) channels.remove(i);
                if(channels.isEmpty()) continue;
            }
            if(session!=null || channel!=null) {
                JsonNode entries=d.path("media").path("sessions");
                if(entries instanceof ArrayNode items) for(int i=items.size()-1;i>=0;i--) {
                    JsonNode s=items.get(i);
                    if(channel!=null && !channel.equals(s.path("channelId").asText()) ||
                       session!=null && !session.equals(s.path("sessionId").asText())) items.remove(i);
                }
                if(session!=null && entries.isEmpty()) continue;
            }
            list.add(d);
        }
        if(list.isEmpty() && !a.isEmpty()) throw new Problem(404,"scope not found");
        out.put("sample",sequence.incrementAndGet()).put("at",Instant.now().toString());
        out.set("metrics",Metrics.sum(list,channel!=null || session!=null));
        out.set("options",db.options());
        Batch task=progress;
        if(task==null) out.putNull("batch"); else out.set("batch",task.view());
        return out;
    }
    private ObjectNode shutdown() {
        closing.set(true);
        gate.writeLock().lock();
        try {
            List<Future<?>> stops=new ArrayList<>();
            for(var d:devices.values()) stops.add(workers.submit(()->d.lifecycle("stop")));
            boolean ok=true;
            for(var f:stops) try { f.get(); } catch(Exception e) { ok=false; }
            ObjectNode result=snapshot(envelope("shutdown",ok),List.copyOf(devices.keySet()),obj());
            if(!ok) result.put("reason","local release incomplete");
            return result;
        } finally { gate.writeLock().unlock(); }
    }
    @Override public synchronized void close() throws IOException {
        if(workers.isShutdown()) return;
        try { shutdown(); }
        finally { workers.shutdown(); timers.shutdownNow(); db.close(); }
    }
}
