package io.github.lunasaw.devicesimulator.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;
import io.github.lunasaw.devicesimulator.core.DeviceManager;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.Flow;
import java.util.regex.Pattern;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;
import static org.mockito.Mockito.*;

/** Bridge the real CLI request publisher to the real HTTP handler without opening a socket. */
public final class CoreWeb implements AutoCloseable {
    private final String token=UUID.randomUUID().toString();
    private final HttpServer server=mock(HttpServer.class);
    private final ControlServer controller;
    private final Path file;
    private final HttpClient client=mock(HttpClient.class);
    private HttpHandler handler;
    private String page;
    private static final String HOST="127.0.0.1:5312";

    public CoreWeb(DeviceManager manager) throws Exception {
        var addr=new InetSocketAddress("127.0.0.1",5312);
        when(server.getAddress()).thenReturn(addr);
        when(server.createContext(eq("/"),any(HttpHandler.class))).thenAnswer(call->{handler=call.getArgument(1);return null;});
        try(var factory=mockStatic(HttpServer.class)) {
            factory.when(()->HttpServer.create(any(InetSocketAddress.class),anyInt())).thenReturn(server);
            controller=new ControlServer(manager,5312,token,true);
        }
        when(client.send(any(HttpRequest.class),any())).thenAnswer(call->{
            HttpRequest request=call.getArgument(0);
            var body=new ByteArrayOutputStream();
            if(request.bodyPublisher().isPresent()) request.bodyPublisher().get().subscribe(new Flow.Subscriber<ByteBuffer>() {
                public void onSubscribe(Flow.Subscription sub) { sub.request(Long.MAX_VALUE); }
                public void onNext(ByteBuffer part) { var bytes=new byte[part.remaining()];part.get(bytes);body.writeBytes(bytes); }
                public void onError(Throwable t) { throw new AssertionError(t); }
                public void onComplete() {}
            });
            return exchange(request.method(),request.uri(),request.headers().firstValue("X-DS-Token").orElseThrow(),
                    body.toByteArray(),false);
        });
        var html=exchange("GET",URI.create("/"),"",new byte[0],true);
        var meta=Pattern.compile("name=\"instance\" content=\"([a-f0-9-]{36})\"").matcher(html.body());
        if(html.statusCode()!=200 || !meta.find()) throw new AssertionError("page token");
        page=meta.group(1);
        file=Files.createTempFile("ds-instance-",".properties",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file,"runId="+manager.runId+"\ntoken="+token+"\nport=5312\n");
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> exchange(String method,URI uri,String key,byte[] bytes,boolean browser) throws Exception {
        var req=mock(HttpExchange.class);
        var h=new Headers();
        h.set("Host",HOST);h.set("Content-Type","application/json");h.set("X-DS-Token",key);
        if(browser) { h.set("Origin","http://"+HOST);h.set("Sec-Fetch-Site","same-origin"); }
        var body=new ByteArrayOutputStream();
        when(req.getRequestURI()).thenReturn(uri);
        when(req.getRequestMethod()).thenReturn(method);
        when(req.getRequestHeaders()).thenReturn(h);
        when(req.getResponseHeaders()).thenReturn(new Headers());
        doReturn(server.getAddress()).when(req).getRemoteAddress();
        when(req.getRequestBody()).thenReturn(new ByteArrayInputStream(bytes));
        when(req.getResponseBody()).thenReturn(body);
        int[] code={0};
        doAnswer(call->{code[0]=call.getArgument(0);return null;}).when(req).sendResponseHeaders(anyInt(),anyLong());
        handler.handle(req);
        HttpResponse<String> result=mock(HttpResponse.class);
        when(result.body()).thenReturn(body.toString(java.nio.charset.StandardCharsets.UTF_8));
        when(result.statusCode()).thenReturn(code[0]);
        return result;
    }
    public ObjectNode page(String route,ObjectNode input,int status) throws Exception {
        var answer=exchange(input==null?"GET":"POST",URI.create(ControlServer.ROOT+route),page,
                input==null?new byte[0]:JSON.writeValueAsBytes(input),true);
        if(answer.statusCode()!=status) throw new AssertionError("page status "+answer.statusCode());
        return JSON.readValue(answer.body(),ObjectNode.class);
    }
    public ObjectNode cli(int expected,String command) throws Exception {
        var builder=mock(HttpClient.Builder.class,RETURNS_SELF);
        when(builder.build()).thenReturn(client);
        var args=new ArrayList<>(List.of(command.split(" ")));
        if(!args.get(0).equals("check")) args.addAll(List.of("--instance",file.toString()));
        args.add("--json");
        var prior=System.out;
        var bytes=new ByteArrayOutputStream();
        int actual;
        try(var factory=mockStatic(HttpClient.class);var output=new PrintStream(bytes)) {
            factory.when(HttpClient::newBuilder).thenReturn(builder);
            System.setOut(output);
            actual=SimulatorCli.execute(args.toArray(String[]::new));
        } finally { System.setOut(prior); }
        var value=JSON.readValue(bytes.toByteArray(),ObjectNode.class);
        if(expected!=actual || bytes.toString().lines().count()!=1 || bytes.toString().contains(token))
            throw new AssertionError(command+" expected "+expected+" got "+actual+" "+value.path("reason"));
        return value;
    }
    public void close() throws IOException {
        try { controller.close(); } finally { Files.deleteIfExists(file); }
    }
}
