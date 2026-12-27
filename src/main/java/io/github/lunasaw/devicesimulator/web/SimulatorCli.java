package io.github.lunasaw.devicesimulator.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import io.github.lunasaw.devicesimulator.core.DeviceManager;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;

public final class SimulatorCli {
    private static final Set<String> LIFE=Set.of("start","stop","restart","register","unregister");
    private static final Map<String,String> ROUTES=Map.of("channel","channels","alarm","alarms","source","sources","fault","faults","create","devices");
    private final Map<String,String> args=new LinkedHashMap<>();
    private final String command;
    private final boolean json;
    private SimulatorCli(String[] argv) {
        command=argv[0];
        for(int i=1;i<argv.length;i++) {
            String key=argv[i];
            require(key.startsWith("--"),"expected option");
            key=key.substring(2);
            boolean flag=Set.of("json","clear","web","all","disableGb","disableOnvif","zlm","no-zlm","disableZlm","no-decoder").contains(key);
            require(flag||i+1<argv.length,"missing value");
            require(args.putIfAbsent(key,flag?"true":argv[++i])==null,"duplicate option");
        }
        json=args.remove("json")!=null;
    }
    private String take(String key) {
        String v=args.remove(key);
        require(v!=null && !v.isBlank(),"missing --"+key);
        return v;
    }
    private void output(ObjectNode node) {
        if(json) System.out.println(node);
        else System.out.println(node.toPrettyString());
    }
    public static int execute(String[] argv) {
        int code;
        String reason;
        try { return new SimulatorCli(argv).run(); }
        catch(Problem e) { code=2;reason=e.getMessage(); }
        catch(IllegalArgumentException e) { code=2;reason="invalid input or configuration"; }
        catch(HttpTimeoutException e) { code=5;reason="request timeout"; }
        catch(Exception e) { code=3;reason="instance unavailable or startup failed"; }
        System.out.println(obj().put("version",1).put("ok",false).put("code",code).put("reason",reason));
        return code;
    }
    private int run() throws Exception {
        if(command.equals("run") || command.equals("check")) {
            Path file=Path.of(take("config")).toAbsolutePath();
            var config=new Properties();
            try(var in=Files.newBufferedReader(file)) { config.load(in); }
            boolean check=command.equals("check");
            Path instance=check?file:Path.of(take("instance")).toAbsolutePath();
            Path state=Path.of(config.getProperty("stateDir",instance+".state")).toAbsolutePath();
            boolean web=args.remove("web")!=null;
            String v2Adapters=args.remove("v2Adapters");
            if(v2Adapters!=null) {
                require(Set.of("loopback","mock","real").contains(v2Adapters.toLowerCase(Locale.ROOT)),"v2Adapters");
                config.setProperty("v2.adapters",v2Adapters.toLowerCase(Locale.ROOT));
            }
            var zlmOptions=extractZlmOptions(config);
            String decoderOpt=args.remove("decoder");
            if(args.remove("no-decoder")!=null) {
                require(decoderOpt==null,"conflicting decoder flags");
                config.setProperty(io.github.lunasaw.devicesimulator.v2.adapter.FfmpegDecoderObserver.PROP_MEDIA_DECODER,"none");
            } else if(decoderOpt!=null) {
                config.setProperty(io.github.lunasaw.devicesimulator.v2.adapter.FfmpegDecoderObserver.PROP_MEDIA_DECODER,decoderOpt);
            }
            int port=Integer.parseInt(config.getProperty("controlPort","0"));
            require(port==0 || port>=1024 && port<=65535,"controlPort");
            require(args.isEmpty(),"unknown option");
            if(check) {
                io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.validateForCheck(zlmOptions);
                try(var manager=new DeviceManager(config,state,true)) {
                    output(manager.request("status",obj()).put("action","check"));
                    return 0;
                }
            }
            return serve(instance,state,config,port,web,zlmOptions);
        }
        return remote(Path.of(take("instance")));
    }

    private io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.Options extractZlmOptions(Properties config) {
        boolean forceOn=args.remove("zlm")!=null;
        boolean forceOff=args.remove("no-zlm")!=null || args.remove("disableZlm")!=null;
        require(!(forceOn && forceOff),"conflicting zlm flags");
        String effectiveAdapters=config.getProperty("v2.adapters",
                System.getProperty("device.simulator.v2.adapters","loopback")).strip().toLowerCase(Locale.ROOT);
        var defaultMode="mock".equals(effectiveAdapters)
                ? io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.Mode.DISABLED
                : io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.Mode.AUTO;
        var opts=io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.Options.fromProperties(config,defaultMode);
        if(forceOn) opts=opts.withMode(io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.Mode.REQUIRED);
        if(forceOff) opts=opts.withMode(io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.Mode.DISABLED);
        String zlmPort=takeEither("zlmPort","zlm-port");
        if(zlmPort!=null) opts=opts.withHttpPort(Integer.parseInt(zlmPort));
        String zlmRtpPort=takeEither("zlmRtpPort","zlm-rtp-port");
        if(zlmRtpPort!=null) opts=opts.withRtpPort(Integer.parseInt(zlmRtpPort));
        String zlmRtpRange=takeEither("zlmRtpRange","zlm-rtp-range");
        if(zlmRtpRange!=null) opts=opts.withRtpPortRange(zlmRtpRange);
        String zlmMediaIp=takeEither("zlmMediaIp","zlm-media-ip");
        if(zlmMediaIp!=null) opts=opts.withMediaIp(zlmMediaIp);
        String zlmBinary=takeEither("zlmBinary","zlm-binary");
        if(zlmBinary!=null) opts=opts.withBinaryOverride(Path.of(zlmBinary));
        String zlmConfig=takeEither("zlmConfig","zlm-config");
        if(zlmConfig!=null) opts=opts.withConfigOverride(Path.of(zlmConfig));
        String zlmThreads=takeEither("zlmThreads","zlm-threads");
        if(zlmThreads!=null) opts=opts.withThreads(Integer.parseInt(zlmThreads));
        String zlmLogLevel=takeEither("zlmLogLevel","zlm-log-level");
        if(zlmLogLevel!=null) opts=opts.withLogLevel(Integer.parseInt(zlmLogLevel));
        return opts;
    }

    private String takeEither(String primary,String alias) {
        String a=args.remove(primary), b=args.remove(alias);
        require(!(a!=null && b!=null),"duplicate option --"+primary+"/--"+alias);
        return a!=null?a:b;
    }
    private static Properties instance(Path file) throws IOException {
        if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException("instance");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) ||
                !Files.getPosixFilePermissions(file).equals(PosixFilePermissions.fromString("rw-------")) ||
                !Files.getOwner(file).equals(file.getFileSystem().getUserPrincipalLookupService()
                        .lookupPrincipalByName(System.getProperty("user.name")))) throw new IOException("private instance required");
        Properties p=new Properties();
        try(InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){p.load(in);}
        if(!p.getProperty("token","").matches("[0-9a-f-]{36}") || !p.getProperty("runId","").matches("[0-9a-f-]{36}"))
            throw new IOException("bad instance");
        return p;
    }
    private int serve(Path file,Path state,Properties config,int port,boolean web,
                      io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.Options zlmOptions) throws Exception {
        if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)) throw new IOException("instance exists");
        String token=UUID.randomUUID().toString();
        String pageToken=UUID.randomUUID().toString();
        Properties v2Config=new Properties();
        v2Config.putAll(config);
        if(!v2Config.containsKey("v2.adapters")) {
            v2Config.setProperty("v2.adapters",System.getProperty("device.simulator.v2.adapters","loopback"));
        }
        if(!v2Config.containsKey(io.github.lunasaw.devicesimulator.v2.adapter.FfmpegDecoderObserver.PROP_MEDIA_DECODER)
                && !"mock".equalsIgnoreCase(v2Config.getProperty("v2.adapters","loopback").strip())) {
            v2Config.setProperty(io.github.lunasaw.devicesimulator.v2.adapter.FfmpegDecoderObserver.PROP_MEDIA_DECODER,"auto");
        }
        try(var manager=new DeviceManager(config,state,false);
            var zlm=io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer.start(state,zlmOptions);
            var v2=openV2WithZlm(state,manager.runId,token,pageToken,web,v2Config,zlm);
            var http=new ControlServer(manager,port,token,pageToken,web,v2.httpHandler())) {
            Path temp=Files.createTempFile(file.getParent(),".instance-",".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            AtomicBoolean published=new AtomicBoolean();
            Thread hook=new Thread(()->{
                try { v2.close(); } catch(RuntimeException ignored) {}
                try { zlm.close(); } catch(RuntimeException ignored) {}
                try { manager.close(); } catch(IOException ignored) {}
                try {
                    if(published.get() && manager.runId.equals(instance(file).getProperty("runId")))
                        Files.delete(file);
                } catch(IOException ignored) {}
            });
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                var props=new Properties();
                props.setProperty("port",Integer.toString(http.port()));
                props.setProperty("runId",manager.runId);
                props.setProperty("token",token);
                props.setProperty("pid",Long.toString(ProcessHandle.current().pid()));
                try(var out=Files.newOutputStream(temp)) { props.store(out,null); }
                Files.createLink(file,temp);
                published.set(true);
                manager.autoStart();
                var out=manager.envelope("run",true).put("web",web)
                        .put("v2Adapters",v2.adapterBundle().mode().name().toLowerCase(Locale.ROOT))
                        .put("control","http://127.0.0.1:"+http.port()+"/");
                var zlmNode=obj().put("embedded",zlm.isRunning()).put("platform",zlm.platform().id());
                if(zlm.isRunning()) {
                    zlmNode.put("apiUrl",zlm.apiUrl()).put("rtpPort",zlm.rtpPort()).put("pid",zlm.pid());
                } else if(zlm.inactiveReason()!=null) {
                    zlmNode.put("reason",zlm.inactiveReason());
                }
                out.set("zlm",zlmNode);
                output(out);
                http.await();
                return 0;
            } finally {
                Files.deleteIfExists(temp);
                hook.run();
                try { Runtime.getRuntime().removeShutdownHook(hook); } catch(IllegalStateException ignored) {}
            }
        }
    }

    private static io.github.lunasaw.devicesimulator.v2.V2Application openV2WithZlm(
            Path state,String runId,String token,String pageToken,boolean web,Properties v2Config,
            io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer zlm) {
        zlm.applyTo(v2Config);
        return new io.github.lunasaw.devicesimulator.v2.V2Application(state,runId,token,pageToken,web,v2Config);
    }
    private static long millis(String raw) {
        require(raw.matches("[0-9]{1,8}(ms|s|m)"),"duration");
        long n=Long.parseLong(raw.replaceAll("[a-z]+",""))*(raw.endsWith("ms")?1:raw.endsWith("s")?1000:60000);
        require(n>0 && n<=3600000,"duration range");
        return n;
    }
    private int remote(Path path) throws Exception {
        boolean wait=command.equals("wait");
        String condition=wait?take("for"):"";
        long timeout=wait||args.containsKey("timeout")?millis(take("timeout")):30000;
        long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
        String route=wait?"status":LIFE.contains(command)?"lifecycle":ROUTES.getOrDefault(command,command);
        ObjectNode input=obj();
        if(LIFE.contains(command)) input.put("action",command);
        for(var item:args.entrySet()) {
            String key=item.getKey(),v=item.getValue();
            switch(key) {
                case "device" -> {
                    if(v.contains(",")) input.set("deviceIds",JSON.valueToTree(v.split(",",-1)));
                    else input.put("deviceId",v);
                }
                case "channel","session" -> input.put(key+"Id",v);
                case "duration" -> input.put("durationMs",millis(v));
                case "longitude","latitude" -> input.put(key,Double.parseDouble(v));
                case "count","concurrency","rate","gbCount","gbPercent","onvifCount","startMs","endMs",
                     "expiration","heartbeatInterval","heartbeatCount" -> input.put(key,Long.parseLong(v));
                case "all","clear","disableGb","disableOnvif" -> input.put(key,true);
                case "channels" -> input.set(key,JSON.readValue(v,ArrayNode.class));
                case "action" -> { require(command.equals("batch"),"action"); input.put(key,v); }
                default -> input.put(key,v);
            }
        }
        if((input.has("deviceIds")||input.has("all"))&&(LIFE.contains(command)||command.equals("delete"))) {
            route="batch"; input.put("action",command);
        }
        boolean get=ControlServer.GET.contains(route);
        require(get || ControlServer.POST.contains(route),"unknown command");
        if(wait) require(Set.of("gb-registered","onvif-ready","idle","sending","stopped").contains(condition),"condition");
        StringBuilder query=new StringBuilder();
        if(get) input.fields().forEachRemaining(e->{
            require(Set.of("deviceId","channelId","sessionId","protocol","role").contains(e.getKey()),"query option");
            query.append(query.isEmpty()?"?":"&").append(e.getKey()).append("=")
                    .append(URLEncoder.encode(e.getValue().asText(),java.nio.charset.StandardCharsets.UTF_8));
        });
        HttpClient client=HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        Properties p=null;
        ObjectNode last=obj();
        Map<String,Long> previous=new HashMap<>();
        while(System.nanoTime()<end) {
            if(p==null) try { p=instance(path); }
            catch(NoSuchFileException e) { if(!wait) throw e; Thread.sleep(50); continue; }
            int port=Integer.parseInt(p.getProperty("port"));
            if(route.equals("shutdown")) input.put("runId",p.getProperty("runId"));
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+ControlServer.ROOT+route+query))
                    .timeout(Duration.ofNanos(Math.max(1,end-System.nanoTime()))).header("X-DS-Token",p.getProperty("token"));
            if(!get) request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(input.toString()));
            if(route.equals("snapshot")) {
                var bytes=client.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
                if(bytes.statusCode()!=200) {
                    output(JSON.readValue(bytes.body(),ObjectNode.class)); return bytes.statusCode()==409?4:2;
                }
                output(obj().put("ok",true).put("runId",p.getProperty("runId")).put("version",1)
                        .put("imageJpeg",Base64.getEncoder().encodeToString(bytes.body())));
                return 0;
            }
            var answer=client.send(request.build(),HttpResponse.BodyHandlers.ofString());
            last=JSON.readValue(answer.body(),ObjectNode.class);
            if(!p.getProperty("runId").equals(last.path("runId").asText()) || answer.statusCode()==403)
                throw new IOException("instance mismatch");
            if(!last.path("ok").asBoolean()) {
                output(last);
                return switch(answer.statusCode()) { case 400,404,422->2; default->4; };
            }
            if(!wait) {
                output(last);
                var m=last.path("metrics");
                return Set.of("stop","shutdown","unregister").contains(command) &&
                    (m.path("unreleased").asInt()>0||m.path("remoteUnconfirmed").asInt()>0)?6:0;
            }
            if(last.path("devices").isEmpty()) throw new Problem(400,"empty selection");
            boolean all=true;
            for(JsonNode d:last.path("devices")) {
                if(condition.equals("gb-registered")&&!d.has("gbTarget")||condition.equals("onvif-ready")&&!d.has("onvifTarget"))
                    throw new Problem(400,"protocol disabled");
                if(d.hasNonNull("error") || condition.equals("gb-registered")&&d.path("gb").path("state").asText().equals("rejected")) {
                    output(last.put("ok",false).put("reason","device failed"));return 4;
                }
                boolean live=false,sending=false;
                for(JsonNode session:d.path("media").path("sessions")) if(session.path("active").asBoolean()) {
                    live=true;
                    long bytes=session.path("bytesSent").asLong();
                    Long old=previous.put(d.path("deviceId").asText()+"/"+d.path("epoch")+"/"+session.path("sessionId"),bytes);
                    sending|=old!=null && bytes>old;
                }
                boolean hit=switch(condition) {
                    case "gb-registered" -> d.path("gb").path("registered").asBoolean();
                    case "onvif-ready" -> d.path("onvif").path("ready").asBoolean();
                    case "sending" -> sending;
                    case "idle" -> !live && !Set.of("starting","stopping").contains(d.path("state").asText());
                    default -> d.path("state").asText().equals("stopped") && !live && d.path("gb").path("inFlight").asInt()==0;
                };
                ((ObjectNode)d).put("conditionMet",hit);
                all&=hit;
            }
            if(all) { output(last.put("condition",condition));return 0; }
            Thread.sleep(Math.min(200,Math.max(1,(end-System.nanoTime())/1_000_000)));
        }
        output(last.put("ok",false).put("reason","timeout").put("condition",condition));
        return 5;
    }
}
