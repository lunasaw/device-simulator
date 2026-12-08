package io.github.lunasaw.devicesimulator.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.core.Coordinator;
import java.io.IOException;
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
    private final Coordinator coordinator;
    private final ObjectMapper json = new ObjectMapper();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2,4,30,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(32),new ThreadPoolExecutor.CallerRunsPolicy());
    private final byte[] page;

    public ConsoleServer(int port, Coordinator c) throws IOException {
        coordinator = c;
        try(var resource=ConsoleServer.class.getResourceAsStream("/index.html")) {
            if(resource==null) throw new IOException("index.html missing");
            page=resource.readAllBytes();
        }
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",port),32);
        server.createContext("/",this::exchange);
        server.setExecutor(workers);
    }
    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }

    private void exchange(HttpExchange request) throws IOException {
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
            if(path.equals("/") && method.equals("GET")) {
                request.getResponseHeaders().set("Content-Security-Policy","default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; base-uri 'none'; frame-ancestors 'none'");
                send(request,200,"text/html; charset=utf-8",page);
                return;
            }
            if(path.equals("/api/status") && method.equals("GET")) { reply(request,200,coordinator.snapshot()); return; }
            if(!method.equals("POST")) { reply(request,404,Map.of("error","NOT_FOUND"));return; }
            try {
                boolean ok;
                switch(path) {
                    case "/api/init" -> {
                        var p=params(request.getRequestURI().getRawQuery());
                        if(!Set.of("gb","onvif","rate","steady","perturbWindow").containsAll(p.keySet()))
                            throw new IllegalArgumentException("UNKNOWN_SCENARIO_PARAM");
                        ok=coordinator.initialize(number(p,"gb",20000),number(p,"onvif",0),number(p,"rate",500),
                            number(p,"steady",1800),number(p,"perturbWindow",0));
                    }
                    case "/api/perturb" -> {
                        var p=params(request.getRequestURI().getRawQuery());
                        if (!Set.of("count").containsAll(p.keySet())) throw new IllegalArgumentException("UNKNOWN_PERTURB_PARAM");
                        ok=coordinator.perturb(number(p,"count",100));
                    }
                    case "/api/start" -> ok=coordinator.start();
                    case "/api/stop","/api/destroy" -> ok=coordinator.stop();
                    default -> { reply(request,404,Map.of("error","NOT_FOUND"));return; }
                }
                if (ok) reply(request,202,coordinator.snapshot());
                else {
                    var snapshot=coordinator.snapshot();
                    reply(request,409,Map.of("error",snapshot.error().isEmpty()?"ACTION_NOT_AVAILABLE":snapshot.error(),"state",snapshot.state()));
                }
            } catch(IllegalArgumentException e) { reply(request,400,Map.of("error","PROTOCOL_CAPACITY_EXCEEDED".equals(e.getMessage()) ? "PROTOCOL_CAPACITY_EXCEEDED" : "INVALID_SCENARIO")); }
        }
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
    @Override public void close() { server.stop(0); workers.shutdownNow(); }
}
