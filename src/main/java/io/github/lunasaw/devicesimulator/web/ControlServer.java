package io.github.lunasaw.devicesimulator.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;
import io.github.lunasaw.devicesimulator.core.DeviceManager;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;

import io.github.lunasaw.devicesimulator.v2.http.V2HttpHandler;

public final class ControlServer implements AutoCloseable {
    static final String ROOT="/sim/v1/";
    static final String V2_ROOT="/sim/v2/";
    static final Set<String> GET=Set.of("status","metrics","snapshot");
    static final Set<String> POST=Set.of("devices","configure","delete","lifecycle","channels","sources",
            "position","alarms","faults","batch","recordings","shutdown");
    private final HttpServer http;
    private final DeviceManager manager;
    private final String token;
    private final String pageToken;
    private final boolean web;
    private final V2HttpHandler v2Handler;
    private final ExecutorService handlers=new ThreadPoolExecutor(4,12,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32),new ThreadPoolExecutor.CallerRunsPolicy());
    private final CountDownLatch stopped=new CountDownLatch(1);
    ControlServer(DeviceManager manager, int port, String token, boolean web) throws IOException {
        this(manager, port, token, UUID.randomUUID().toString(), web, null);
    }
    public ControlServer(DeviceManager manager, int port, String token, boolean web, V2HttpHandler v2Handler) throws IOException {
        this(manager, port, token, UUID.randomUUID().toString(), web, v2Handler);
    }
    public ControlServer(DeviceManager manager, int port, String token, String pageToken, boolean web, V2HttpHandler v2Handler) throws IOException {
        this.manager=manager;
        this.token=token;
        this.pageToken=pageToken == null ? UUID.randomUUID().toString() : pageToken;
        this.web=web;
        this.v2Handler=v2Handler;
        http=HttpServer.create(new InetSocketAddress("127.0.0.1",port),32);
        http.setExecutor(handlers);
        http.createContext("/",this::handle);
        http.start();
    }
    void await() throws InterruptedException { stopped.await(); }
    public int port() { return http.getAddress().getPort(); }
    public String pageToken() { return pageToken; }
    private static ObjectNode query(String raw) {
        ObjectNode q=obj();
        if(raw!=null) for(String item:raw.split("&",-1)) {
            String[] pair=item.split("=",2);
            require(pair.length==2 && !q.has(pair[0]),"query");
            q.put(pair[0],URLDecoder.decode(pair[1],StandardCharsets.UTF_8));
        }
        return q;
    }
    private void handle(HttpExchange exchange) throws IOException {
        boolean finish=false;
        try(exchange) {
            String path=exchange.getRequestURI().getRawPath();
            if (v2Handler != null && path != null && path.startsWith(V2_ROOT)) {
                v2Handler.handle(exchange, port());
                return;
            }
            var headers=exchange.getResponseHeaders();
            headers.set("Cache-Control","no-store");
            headers.set("X-Content-Type-Options","nosniff");
            headers.set("Content-Security-Policy","default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            String operation=path.startsWith(ROOT)?path.substring(ROOT.length()):"unknown";
            int status=200;
            ObjectNode response;
            try {
                var h=exchange.getRequestHeaders();
                String host="127.0.0.1:"+port();
                if(!host.equals(h.getFirst("Host")) || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                        || (h.containsKey("Origin") && !("http://"+host).equals(h.getFirst("Origin")))
                        || "cross-site".equals(h.getFirst("Sec-Fetch-Site"))) throw new Problem(403,"origin");
                if(web && "GET".equals(exchange.getRequestMethod()) &&
                        Set.of("/","/device.js","/device.css","/console.css").contains(path)) {
                    try(var stream=getClass().getResourceAsStream(path.equals("/")?"/device.html":path)) {
                        if(stream==null) throw new Problem(404,"asset");
                        String mime=path.equals("/")?"text/html":path.endsWith(".js")?"text/javascript":"text/css";
                        headers.set("Content-Type",mime+"; charset=utf-8");
                        byte[] body=stream.readAllBytes();
                        if(path.equals("/")) body=new String(body,StandardCharsets.UTF_8)
                                .replace("PAGE_ACCESS",pageToken).getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200,body.length);
                        exchange.getResponseBody().write(body);
                        return;
                    }
                }
                String supplied=h.getFirst("X-DS-Token");
                boolean sameSite=web && "same-origin".equals(h.getFirst("Sec-Fetch-Site")) && pageToken.equals(supplied);
                if(!sameSite && (supplied==null || !MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8)))) throw new Problem(403,"instance token");
                if(!GET.contains(operation) && !POST.contains(operation)) throw new Problem(404,"unknown path");
                String method=GET.contains(operation)?"GET":"POST";
                if(!method.equals(exchange.getRequestMethod())) throw new Problem(405,"method");
                ObjectNode input;
                if(method.equals("GET")) input=query(exchange.getRequestURI().getRawQuery());
                else {
                    require(exchange.getRequestURI().getRawQuery()==null,"unexpected query");
                    String mime=h.getFirst("Content-Type");
                    require(mime!=null && "application/json".equalsIgnoreCase(mime.split(";",2)[0].strip()),"expected JSON");
                    byte[] body=exchange.getRequestBody().readNBytes(65537);
                    require(body.length<=65536,"payload too large");
                    try { input=JSON.readValue(body,ObjectNode.class); }
                    catch(IOException ex) { throw new Problem(400,"invalid JSON"); }
                    require(input!=null,"missing body");
                }
                if(operation.equals("snapshot")) {
                    byte[] bytes=manager.snapshotJpeg(input);
                    headers.set("Content-Type","image/jpeg");
                    exchange.sendResponseHeaders(200,bytes.length);
                    exchange.getResponseBody().write(bytes);
                    return;
                }
                response=manager.request(operation,input);
                finish=operation.equals("shutdown");
                if(!response.path("ok").asBoolean()) status=409;
            } catch(RuntimeException ex) {
                status=ex instanceof Problem p?p.status:ex instanceof IllegalArgumentException?400:
                        ex instanceof IllegalStateException?409:500;
                response=manager.envelope(operation,false).put("reason",ex instanceof Problem?ex.getMessage():
                        status==400?"invalid input or configuration":status==409?"invalid state":"internal error");
            }
            headers.set("Content-Type","application/json; charset=utf-8");
            byte[] data=JSON.writeValueAsBytes(response);
            exchange.sendResponseHeaders(status,data.length);
            exchange.getResponseBody().write(data);
        } finally { if(finish) stopped.countDown(); }
    }
    @Override public void close() {
        http.stop(1);
        handlers.shutdownNow();
        stopped.countDown();
    }
}
