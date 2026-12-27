package io.github.lunasaw.devicesimulator.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.gb.SingleGbWeb;
import io.github.lunasaw.devicesimulator.v2.Ipv4Literal;
import io.github.lunasaw.devicesimulator.v2.http.SecurityGuard;
import io.github.lunasaw.devicesimulator.v2.http.V2HttpHandler;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class ConsoleServer implements AutoCloseable {
    private final HttpServer server;
    private HttpServer lan;
    private final SingleGbWeb manual;
    private final Coordinator coordinator;
    private final NativeRuns nativeRuns;
    /** Optional DS2 control plane (/sim/v2/*); null keeps the console-only entry. */
    private final V2HttpHandler v2Handler;
    private final String pageToken;
    private final Object mutation = new Object();
    private final ObjectMapper json = new ObjectMapper();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2,4,30,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(32),new ThreadPoolExecutor.CallerRunsPolicy());

    public ConsoleServer(int port, Coordinator c) throws IOException {
        this(port,c,null);
    }
    ConsoleServer(int port, Coordinator c, NativeRuns n) throws IOException {
        this(port,c,n,null,null);
    }
    ConsoleServer(int port, Coordinator c, NativeRuns n, V2HttpHandler v2, String v2PageToken) throws IOException {
        coordinator = c; nativeRuns=n;
        v2Handler=v2;
        pageToken=v2==null || v2PageToken==null ? "" : v2PageToken;
        server=HttpServer.create(new InetSocketAddress("1".equals(System.getenv("DS_CONTAINER_HTTP"))?"0.0.0.0":"127.0.0.1",port),32);
        server.createContext("/",this::exchange);
        server.setExecutor(workers);
        String bundle=System.getenv("DEVICE_SIMULATOR_SIP_CONFIG_FILE");
        if (bundle!=null) manual=SingleGbWeb.mount(server,bundle);
        else if ("1".equals(System.getenv("DS_SINGLE_DEMO"))) manual=SingleGbWeb.mountDemo(server);
        else manual=null;
    }
    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }

    /** Only the V2 page, its API and the explicitly configured local baseline. */
    void startLanConsole(String ip, boolean baseline) throws IOException {
        if (ip == null || ip.isBlank()) return;
        if (v2Handler == null || pageToken.isBlank() || server.getAddress().getAddress().isAnyLocalAddress()
                || !Ipv4Literal.matches(ip) || !InetAddress.getByName(ip).isSiteLocalAddress()) {
            throw new IllegalArgumentException("DS_V2_CONSOLE_IP requires V2, a private IPv4 address and a loopback console");
        }
        lan = HttpServer.create(new InetSocketAddress(ip, port()), 32);
        lan.setExecutor(workers);
        lan.createContext("/", request -> {
            try (request) {
                String path = request.getRequestURI().getRawPath();
                if (path != null && path.startsWith(ControlServer.V2_ROOT)) {
                    v2Handler.handleLanPage(request, port());
                } else if (baseline && path != null && Set.of("/api/status", "/api/init", "/api/start", "/api/stop").contains(path)) {
                    if (!v2Handler.acceptsLanPageRequest(request, port())) {
                        reply(request, 403, Map.of("error", "ORIGIN_REJECTED"));
                    } else {
                        baselineExchange(request, path, request.getRequestMethod(), true);
                    }
                } else if (!SecurityGuard.lanPageAllowed(request, port())) {
                    reply(request, 403, Map.of("error", "ORIGIN_REJECTED"));
                } else if (!WebAppAssets.tryServe(request, path, pageToken, "v2")) {
                    reply(request, 404, Map.of("error", "NOT_FOUND"));
                }
            }
        });
        lan.start();
    }

    private void exchange(HttpExchange request) throws IOException {
        String rawPath=request.getRequestURI().getRawPath();
        if(v2Handler!=null && rawPath!=null && rawPath.startsWith(ControlServer.V2_ROOT)) {
            // Same pipeline as the instance console: loopback Host/Origin checks, page token, strict schema.
            try(request) { v2Handler.handle(request, port()); }
            return;
        }
        try(request) {
            String host=request.getRequestHeaders().getFirst("Host");
            String origin=request.getRequestHeaders().getFirst("Origin");
            String referrer=request.getRequestHeaders().getFirst("Referer");
            Set<String> accepted=Set.of("127.0.0.1:"+port(),"localhost:"+port());
            if(host==null || !accepted.contains(host) || (origin!=null && !origin.equals("http://"+host))
                    || (referrer!=null && !referrer.startsWith("http://"+host+"/"))) {
                reply(request,403,Map.of("error","CROSS_ORIGIN_REJECTED")); return;
            }
            String path=request.getRequestURI().getPath(), method=request.getRequestMethod();
            if(path.equals("/api/status")) { baselineExchange(request, path, method, false); return; }
            if(path.startsWith("/api/native/")) { nativeExchange(request,path,method); return; }
            if(method.equals("GET") && WebAppAssets.tryServe(request, path, pageToken, v2Handler!=null ? "v2" : "console")) {
                return;
            }
            baselineExchange(request, path, method, false);
        }
    }

    private void baselineExchange(HttpExchange request, String path, String method, boolean lanRequest) throws IOException {
        if (path.equals("/api/status") && method.equals("GET")) {
            reply(request, 200, coordinator.snapshot());
            return;
        }
        if(!method.equals("POST")) { reply(request,404,Map.of("error","NOT_FOUND"));return; }
        try {
            boolean ok;
            synchronized(mutation) {
                if (nativeRuns!=null && nativeRuns.blocksLegacy()) { reply(request,409,Map.of("error","NATIVE_RUN_FENCED")); return; }
                switch(path) {
                    case "/api/init" -> {
                        var p=params(request.getRequestURI().getRawQuery());
                        var fields = Set.of("gb","onvif","rate","steady");
                        if (!fields.containsAll(p.keySet()) || (lanRequest && !p.keySet().equals(fields)))
                            throw new IllegalArgumentException("UNKNOWN_SCENARIO_PARAM");
                        ok=coordinator.initialize(number(p,"gb",20000),number(p,"onvif",0),number(p,"rate",500),
                            number(p,"steady",1800));
                    }
                    case "/api/start" -> ok=coordinator.start();
                    case "/api/stop","/api/destroy" -> ok=coordinator.stop();
                    default -> { reply(request,404,Map.of("error","NOT_FOUND"));return; }
                }
            }
            if (ok) reply(request,202,coordinator.snapshot());
            else {
                var snapshot=coordinator.snapshot();
                reply(request,409,Map.of("error",snapshot.error().isEmpty()?"ACTION_NOT_AVAILABLE":snapshot.error(),"state",snapshot.state()));
            }
        } catch(IllegalArgumentException e) { reply(request,400,Map.of("error","INVALID_SCENARIO")); }
    }

    private void nativeExchange(HttpExchange request,String path,String method) throws IOException {
        if(nativeRuns==null){ reply(request,404,Map.of("error","NATIVE_RUNNER_UNAVAILABLE"));return; }
        if(method.equals("GET") && path.equals("/api/native/config")) { reply(request,200,nativeRuns.taskConfig());return; }
        if(method.equals("GET") && path.equals("/api/native/status")) { reply(request,200,nativeRuns.snapshot());return; }
        String reportId=null;
        if(method.equals("GET") && path.startsWith("/api/native/reports/")) {
            String[] parts=path.substring("/api/native/reports/".length()).split("/",2);
            reportId=parts[0];
            path="/api/native/report"+(parts.length==2?"/"+parts[1]:"");
        }
        if(method.equals("GET") && path.equals("/api/native/report")) {
            var bytes=nativeRuns.report(reportId);
            if(bytes==null){ reply(request,404,Map.of("error","REPORT_UNAVAILABLE"));return; }
            request.getResponseHeaders().set("Content-Security-Policy","sandbox allow-downloads; default-src 'none'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; frame-ancestors 'none'");
            send(request,200,"text/html; charset=utf-8",bytes);
            return;
        }
        if(method.equals("GET") && path.startsWith("/api/native/report/")) {
            String name=path.substring("/api/native/report/".length());
            var bytes=nativeRuns.reportCsv(reportId,name);
            if(bytes==null){ reply(request,404,Map.of("error","REPORT_UNAVAILABLE"));return; }
            request.getResponseHeaders().set("Content-Disposition","attachment; filename="+name);
            send(request,200,"text/csv; charset=utf-8",bytes);
            return;
        }
        if(!method.equals("POST")) { reply(request,404,Map.of("error","NOT_FOUND"));return; }
        try {
            boolean ok;
            var fields=params(request.getRequestURI().getRawQuery());
            NativeRuns.TaskInput task=null;
            if (path.equals("/api/native/start")) {
                byte[] body=request.getRequestBody().readNBytes(2049);
                if (body.length>2048) throw new IllegalArgumentException();
                if (body.length==0) {
                    if(!fields.keySet().equals(Set.of("profile"))) throw new IllegalArgumentException();
                    task=new NativeRuns.TaskInput(NativeRuns.profile(fields.get("profile")).id(),null);
                } else {
                    var types=request.getRequestHeaders().get("Content-Type");
                    if(!fields.isEmpty() || types==null || types.size()!=1
                        || !types.get(0).split(";",2)[0].strip().equalsIgnoreCase("application/json"))
                        throw new IllegalArgumentException();
                    try {
                        task=nativeRuns.validateTask(json.reader()
                            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body));
                    } catch (com.fasterxml.jackson.core.JacksonException invalidJson) {
                        throw new IllegalArgumentException();
                    }
                }
            }
            try(var draft=task) {
            synchronized(mutation) {
                switch(path) {
                    case "/api/native/start" -> ok=coordinator.permitsNativeRun() && nativeRuns.start(draft);
                    case "/api/native/stop" -> {
                        if(!fields.isEmpty()) throw new IllegalArgumentException();
                        ok=nativeRuns.stop();
                    }
                    case "/api/native/reset" -> {
                        if(!fields.isEmpty()) throw new IllegalArgumentException();
                        ok=nativeRuns.reset();
                    }
                    default -> { reply(request,404,Map.of("error","NOT_FOUND"));return; }
                }
            }
            }
            reply(request,ok?202:409,nativeRuns.snapshot());
        } catch(IllegalArgumentException invalid) { reply(request,400,Map.of("error","INVALID_NATIVE_PROFILE")); }
    }
    private static int number(Map<String,String> p,String key,int fallback) {
        return p.containsKey(key)?Integer.parseInt(p.get(key)):fallback;
    }
    private static Map<String,String> params(String query) {
        var m=new HashMap<String,String>();
        if(query==null||query.isEmpty())return m;
        if(query.length()>256)throw new IllegalArgumentException();
        for(var item:query.split("&")) {
            var kv=item.split("=",2);
            if(kv.length!=2 || m.putIfAbsent(kv[0],URLDecoder.decode(kv[1],StandardCharsets.UTF_8))!=null)
                throw new IllegalArgumentException();
        }
        return m;
    }
    private void reply(HttpExchange request,int code,Object data) throws IOException {
        send(request,code,"application/json; charset=utf-8",json.writeValueAsBytes(data));
    }
    private static void send(HttpExchange request,int code,String contentType,byte[] bytes) throws IOException {
        request.getResponseHeaders().set("Content-Type",contentType);
        request.getResponseHeaders().set("Cache-Control","no-store");
        request.getResponseHeaders().set("X-Content-Type-Options","nosniff");
        request.sendResponseHeaders(code,bytes.length);
        try(var out=request.getResponseBody()){out.write(bytes);}
    }
    @Override public void close() { if(lan!=null) lan.stop(0);
        if(manual!=null) manual.close();
        server.stop(0); workers.shutdownNow(); }
}
