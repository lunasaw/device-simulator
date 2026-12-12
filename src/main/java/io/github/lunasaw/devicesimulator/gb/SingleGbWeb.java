package io.github.lunasaw.devicesimulator.gb;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public final class SingleGbWeb implements AutoCloseable {
    private final GbEngine engine;
    private final String device;
    private final Clock stationClock;
    private final HttpServer server;
    private final String authority;
    private final boolean mounted;
    private final java.util.concurrent.ExecutorService handlers=Executors.newFixedThreadPool(3);
    private final java.util.concurrent.ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor();
    private final Semaphore operation=new Semaphore(1);
    private final byte[] html=resource("/single-gb.html"), script=resource("/single-gb.js");
    private volatile String notice="unregistered";
    private volatile boolean closing;

    SingleGbWeb(GbEngine engine,String device,int port,Clock stationClock) throws IOException {
        this(engine,device,stationClock,HttpServer.create(new InetSocketAddress("127.0.0.1",port),8),false);
    }

    public static SingleGbWeb mount(HttpServer server,String configPath) throws IOException {
        var config=ManagedSipBundle.read(java.nio.file.Path.of(configPath));
        var clock=Clock.system(SingleGbMain.positionZone(System.getenv("DEVICE_SIMULATOR_POSITION_ZONE")));
        var engine=new GbEngine(config.host(),config.port(),config.serverId(),
            device -> config.deviceId().equals(device) ? config.password() : null,true,null,config.commandPort());
        try {
            var web=new SingleGbWeb(engine,config.deviceId(),clock,server,true);
            web.beginHeartbeat();
            return web;
        } catch (IOException | RuntimeException e) {
            engine.close();
            throw e;
        }
    }

    private SingleGbWeb(GbEngine engine,String device,Clock stationClock,HttpServer server,boolean mounted) throws IOException {
        this.mounted=mounted;
        this.engine=engine;
        this.device=device;
        this.stationClock=Objects.requireNonNull(stationClock);
        this.authority="127.0.0.1:"+server.getAddress().getPort();
        this.server=server;
        if (!mounted) server.setExecutor(handlers);
        server.createContext(mounted?"/manual/":"/",this::handle);
    }

    void run() throws InterruptedException {
        server.start();
        beginHeartbeat();
        System.out.println("Single GB simulator: http://"+authority+"/");
        new CountDownLatch(1).await();
    }

    private void beginHeartbeat() {
        // Keep an accepted lease alive without registering or renewing it automatically.
        heartbeat.scheduleWithFixedDelay(() -> {
            if (closing || !operation.tryAcquire()) return;
            try {
                if (engine.registered(device)) engine.tick(device,false).get(3,TimeUnit.SECONDS);
            } catch (Exception ignored) { /* A Keepalive is not a successful REGISTER. */ }
            finally { operation.release(); }
        },10,10,TimeUnit.SECONDS);
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            var headers=x.getRequestHeaders();
            String host=headers.getFirst("Host");
            if (!authority.equals(host) && !(mounted && ("localhost:"+server.getAddress().getPort()).equals(host))) {
                json(x,403,"{\"result\":\"forbidden\"}");
                return;
            }
            String path=x.getRequestURI().getRawPath();
            if (mounted) path=path.substring("/manual".length());
            if (x.getRequestURI().getRawQuery()!=null) {
                json(x,400,"{\"result\":\"unexpected_query\"}");
                return;
            }
            if ("GET".equals(x.getRequestMethod())) {
                switch (path) {
                    case "/" -> send(x,200,"text/html; charset=utf-8",html);
                    case "/single-gb.js" -> send(x,200,"text/javascript; charset=utf-8",script);
                    case "/api/status" -> json(x,200,status());
                    default -> json(x,404,"{\"result\":\"not_found\"}");
                }
                return;
            }
            if (!"POST".equals(x.getRequestMethod())) {
                json(x,405,"{\"result\":\"method_not_allowed\"}");
                return;
            }
            if (!("http://"+host).equals(headers.getFirst("Origin"))
                    || !"1".equals(headers.getFirst("X-Simulator-Action"))) {
                json(x,403,"{\"result\":\"forbidden\"}");
                return;
            }
            if (headers.containsKey("Transfer-Encoding")
                    || !"0".equals(headers.getFirst("Content-Length"))) {
                json(x,400,"{\"result\":\"unexpected_body\"}");
                return;
            }
            if (closing || !operation.tryAcquire()) {
                json(x,409,"{\"result\":\"busy\"}");
                return;
            }
            try {
                GbEngine.Outcome result;
                switch (path) {
                    case "/api/register" -> {
                        notice="unconfirmed";
                        result=engine.manualRegister(device).get(6,TimeUnit.SECONDS);
                        if (result.accepted()) notice="registered";
                    }
                    case "/api/unregister" -> {
                        if ("unregistered".equals(notice)) {
                            json(x,409,"{\"result\":\"not_registered\"}");
                            return;
                        }
                        notice="unconfirmed";
                        result=engine.manualUnregister(device).get(6,TimeUnit.SECONDS);
                        if (result.accepted()) notice="unregistered";
                    }
                    case "/api/position" -> result=engine.reportSyntheticPosition(device,stationClock).get(6,TimeUnit.SECONDS);
                    default -> {
                        json(x,404,"{\"result\":\"not_found\"}");
                        return;
                    }
                }
                json(x,"not_registered".equals(result.result())?409:200,
                        "{\"result\":\""+result.result()+"\",\"sipStatus\":"+result.sipStatus()+"}");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                json(x,503,"{\"result\":\"no_confirmation\"}");
            } catch (Exception e) {
                json(x,503,"{\"result\":\"no_confirmation\"}");
            } finally { operation.release(); }
        }
    }

    private String status() {
        String state=engine.registered(device)?"registered":"registered".equals(notice)?"expired":notice;
        return "{\"device\":\""+device+"\",\"registration\":\""+state+"\",\"longitude\":-140.0,\"latitude\":0.0}";
    }

    private static byte[] resource(String name) throws IOException {
        try (var s=SingleGbWeb.class.getResourceAsStream(name)) {
            if (s==null) throw new IOException("Missing web resource");
            return s.readAllBytes();
        }
    }

    private static void json(HttpExchange x,int status,String body) throws IOException {
        send(x,status,"application/json; charset=utf-8",body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange x,int status,String type,byte[] bytes) throws IOException {
        var h=x.getResponseHeaders();
        h.set("Content-Type",type);
        h.set("Cache-Control","no-store");
        h.set("X-Content-Type-Options","nosniff");
        h.set("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
        x.sendResponseHeaders(status,bytes.length);
        x.getResponseBody().write(bytes);
    }

    @Override public synchronized void close() {
        if (closing) return;
        closing=true;
        heartbeat.shutdown();
        boolean acquired=false;
        try {
            acquired=operation.tryAcquire(7,TimeUnit.SECONDS);
            if (acquired && !"unregistered".equals(notice)) engine.manualUnregister(device).get(6,TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) { /* Do not claim the peer confirmed cleanup. */ }
        finally {
            if (acquired) operation.release();
            if (mounted) engine.close(); else server.stop(0);
            handlers.shutdownNow();
        }
    }
}
