package io.github.lunasaw.onvif.server;

import com.sun.net.httpserver.*;
import io.github.lunasaw.onvif.client.DigestClientFixture;
import io.github.lunasaw.onvif.server.CameraContract.Camera;
import io.github.lunasaw.onvif.server.CameraContract.Exchange;
import org.w3c.dom.Element;

import java.io.*;
import java.net.*;
import java.time.*;
import java.util.*;
import static io.github.lunasaw.onvif.server.OnvifWire.*;
import static io.github.lunasaw.devicesimulator.onvif.OnvifIdentityFixture.identity;

/** Mock SOAP only. SharedEndpoint is a callback, never a bound transport. */
public final class OnvifContracts {
    static final String DEVICE_PATH = "device_service";
    static final String INFO = "<tds:GetDeviceInformation/>";
    static final String CLOCK = "<tds:GetSystemDateAndTime/>";
    static final String NETWORK = "<tds:GetNetworkInterfaces/>";
    static final URI ORIGIN = URI.create("http://127.0.0.1:38888");
    static final String LOC = "onvif://www.onvif.org/location/";
    private static final Map<UUID,OnvifServer> mounted = new LinkedHashMap<>();
    private static final Set<String> passed = new HashSet<>();

    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    static void pass(String id, String behavior) {
        check(passed.add(id) && !behavior.isBlank() && !behavior.contains("\t"), "duplicate or empty " + id);
        System.out.println("PASS\tONVIF-" + id + "\t" + behavior);
    }

    static Element first(Element scope, String ns, String name) {
        var node = (Element) scope.getElementsByTagNameNS(ns,name).item(0);
        check(node != null, "missing " + name + " in " + scope.getTagName());
        return node;
    }

    static List<Element> all(Element scope, String ns, String name) {
        var rows = scope.getElementsByTagNameNS(ns,name);
        var result = new ArrayList<Element>();
        for (int i=0; i<rows.getLength(); i++) result.add((Element)rows.item(i));
        return result;
    }

    static String text(Element scope, String ns, String name) {
        var v = first(scope,ns,name).getTextContent().strip();
        check(!v.isEmpty(),"empty " + name);
        return v;
    }

    enum Auth { OPEN, WSSE_TOKEN, HTTP_DIGEST }

    static OnvifServer camera(Camera c) throws IOException {
        return mount(c, Auth.OPEN, ORIGIN, false, 3750, null, null, null);
    }

    static OnvifServer mount(Camera c, Auth auth, URI origin, boolean multicast, int port,
                             URI replay, Instant start, Instant end) throws IOException {
        String bind = multicast ? "192.168.30.10" : "127.0.0.1";
        boolean secure = auth != Auth.OPEN;
        var cfg = new OnvifServer.Config(bind,0,multicast?3702:0,
            URI.create("rtsp://"+bind+":5000/main"),URI.create("rtsp://"+bind+":5000/sub"),"Model-"+c.serial,
            secure?"fixture":null,secure?"mock-pass":null,multicast,replay,start,end);
        UUID uuid = identity("lab",c.serial);
        var ext = new OnvifServer.Extensions(null,null,null,c,c,origin,List.of(LOC+c.serial),false,auth==Auth.HTTP_DIGEST);
        var mock = new OnvifServer.SharedEndpoint(38080, s -> mounted.remove(uuid,s));
        var sdk = new OnvifServer(cfg,new OnvifServer.Identity(uuid,c.serial),ignored -> {},mock,port,ext);
        check(mounted.putIfAbsent(uuid,sdk)==null,"duplicate mock EPR");
        return sdk;
    }

    static Exchange call(OnvifServer s, String path, String request, int status) throws Exception {
        Exchange e = new Exchange(s.endpoint().resolve(path),request);
        s.handle(e);
        check(e.closed && e.status==status,path + " expected " + status + " got " + e.status);
        if (request!=null && status!=404) {
            Element op = operation(parse(xml(envelope(request))));
            Element answer = e.op();
            check(status==200 ? tag(answer,op.getNamespaceURI(),op.getLocalName()+"Response")
                    : tag(answer,S,"Fault"), "unexpected SOAP response for " + op.getLocalName());
        }
        return e;
    }

    static Element soap(OnvifServer s, String path, String request) throws Exception {
        return call(s,path,request,200).op();
    }

    static Element device(OnvifServer s,String request) throws Exception { return soap(s,DEVICE_PATH,request); }

    static Map<String,String> services(OnvifServer s) throws Exception {
        var list = device(s,"<tds:GetServices><tds:IncludeCapability>false</tds:IncludeCapability></tds:GetServices>");
        var urls = new LinkedHashMap<String,String>();
        for (var item: all(list,DEVICE,"Service")) {
            String ns = text(item,DEVICE,"Namespace"), addr = text(item,DEVICE,"XAddr");
            check(urls.putIfAbsent(ns,addr)==null && addr.startsWith(s.endpoint().resolve("./").toString()),"service origin");
        }
        return urls;
    }

    private static byte[] discovery(String ns, String method, String body, String id) {
        String a = ns.equals(DISCOVERY) ? WSA : WSA10;
        return xml("<s:Envelope xmlns:s='"+S+"' xmlns:a='"+a+"' xmlns:d='"+ns+"'><s:Header>"
            + element("a:Action",ns+"/"+method)+element("a:MessageID",id)
            + "</s:Header><s:Body><d:"+method+">"+body+"</d:"+method+"></s:Body></s:Envelope>");
    }

    private static Element match(OnvifServer s, String ns, String method, String body, String expected) throws Exception {
        String id = "urn:uuid:"+UUID.randomUUID();
        byte[] response = s.groupProbe(discovery(ns,method,body,id));
        check(response!=null, "missing " + method + " response");
        var env = parse(response);
        String a = ns.equals(DISCOVERY) ? WSA : WSA10;
        var header = child(env,S,"Header");
        check(id.equals(value(header,a,"RelatesTo")) && (ns+"/"+method+"Matches").equals(value(header,a,"Action")),
            "response correlation");
        var result = first(operation(env),ns,method+"Match");
        check(expected.equals(text(result,a,"Address")) && text(result,ns,"XAddrs").equals(s.endpoint().toString()),"EPR or XAddr");
        return result;
    }

    private static void discovery() throws Exception {
        var c = new Camera("D7");
        String a = "urn:uuid:"+identity("lab","D7"), b = "urn:uuid:"+identity("lab","D8");
        byte[] probe = discovery(DISCOVERY,"Probe","","urn:uuid:probe");
        try (var peer = mount(new Camera("D8"),Auth.OPEN,ORIGIN,false,3760,null,null,null)) {
            String oldSerial;
            try (var s = camera(c)) {
                oldSerial = text(device(s,INFO),DEVICE,"SerialNumber");
                check(!a.equals(b) && !s.endpoint().equals(peer.endpoint()),"separate devices");
                match(s,DISCOVERY,"Probe","",a);
                match(peer,DISCOVERY,"Probe","",b);
                var selector = element("d:Scopes",LOC+"D7");
                var scoped = match(s,DISCOVERY,"Probe",selector,a);
                check(peer.groupProbe(discovery(DISCOVERY,"Probe",selector,"p"))==null,"scope leaked");
                String bad = "<d:Scopes MatchBy='unknown'>"+LOC+"D7</d:Scopes>";
                check(s.groupProbe(discovery(DISCOVERY,"Probe",bad,"p"))==null,"invalid matching mode");
                s.updateScopes(List.of(LOC+"updated"));
                var next = match(s,DISCOVERY,"Probe",element("d:Scopes",LOC+"updated"),a);
                check(Integer.parseInt(text(next,DISCOVERY,"MetadataVersion"))>
                    Integer.parseInt(text(scoped,DISCOVERY,"MetadataVersion")) &&
                    s.groupProbe(discovery(DISCOVERY,"Probe",selector,"p"))==null,"scope refresh");
                pass("DISCOVERY-004","按位置过滤 D7，错误匹配规则无响应，更新后旧范围失效且版本递增");
                var metadata = new DiscoveryMetadata(identity("lab","D7"),List.of(LOC+"updated"));
                String instance = null;
                int last = 0;
                for (boolean hello : List.of(true,false)) {
                    var env = parse(metadata.notice(hello,s.endpoint()));
                    var seq = first(env,DISCOVERY,"AppSequence");
                    var number = Integer.parseInt(seq.getAttribute("MessageNumber"));
                    check(number>last && (hello || seq.getAttribute("InstanceId").equals(instance)) &&
                        tag(operation(env),DISCOVERY,hello?"Hello":"Bye") &&
                        text(operation(env),WSA,"Address").equals(a) && text(operation(env),DISCOVERY,"XAddrs").equals(s.endpoint().toString()),
                        "notice identity or sequence");
                    last=number;
                    instance=seq.getAttribute("InstanceId");
                }
                pass("DISCOVERY-005","内存 Hello 和 Bye 共享实例、EPR 和设备地址，消息序号递增");
                String ref = "<a:EndpointReference>"+element("a:Address",a)+"</a:EndpointReference>";
                match(s,DISCOVERY11,"Resolve",ref,a);
                check(peer.groupProbe(discovery(DISCOVERY11,"Resolve",ref,"p"))==null,"foreign EPR");
                check(s.localEndpoint().getPort()==peer.localEndpoint().getPort() &&
                    s.discoveryPort()!=peer.discoveryPort(),"shared HTTP and distinct discovery ports");
                call(peer,s.endpoint().getPath(),INFO,404);
                check(text(device(s,INFO),DEVICE,"SerialNumber").equals("D7"),"wrong UUID route");
                s.close();
                check(s.groupProbe(discovery(DISCOVERY11,"Resolve",ref,"late"))==null,"retired EPR");
                pass("DISCOVERY-006","Resolve 仅返回当前 EPR 对应的地址，其他相机和退出后的设备不应答");
                check(s.groupProbe(probe)==null && mounted.size()==1,"removed camera still responds");
                match(peer,DISCOVERY,"Probe","",b);
                pass("DISCOVERY-001","双机 ProbeMatches 逐项关联请求和唯一地址，移除一机后仅对照机响应");
                call(s,DEVICE_PATH,INFO,404);
                check(text(device(peer,INFO),DEVICE,"SerialNumber").equals("D8"),"peer lost");
            }
            try (var rebound = camera(new Camera("D7"))) {
                match(rebound,DISCOVERY,"Probe","",a);
                check(oldSerial.equals(text(device(rebound,INFO),DEVICE,"SerialNumber")) &&
                    !oldSerial.equals(text(device(peer,INFO),DEVICE,"SerialNumber")) &&
                    !identity("lab","D7").equals(identity("lab2","D7")),"namespace or rebinding");
                pass("DISCOVERY-003","重新绑定后 EPR 和序列号稳定，另一设备和另一命名空间使用不同 EPR");
            }
        }
        check(mounted.isEmpty(),"shared endpoint release");
        pass("DISCOVERY-009","共享 HTTP 端口按 UUID 隔离，发现端口独立，末台移除时释放最后一份 Mock 路由");
        try (var multi = mount(new Camera("multi"),Auth.OPEN,null,true,3702,null,null,null)) {
            check(multi.discoveryHost().equals("239.255.255.250") && multi.discoveryPort()==3702,"multicast configuration");
            match(multi,DISCOVERY,"Probe",element("d:Types","NetworkVideoTransmitter"),"urn:uuid:"+identity("lab","multi"));
            multi.close();
            check(multi.groupProbe(probe)==null && mounted.isEmpty(),"multicast route cleanup");
            pass("DISCOVERY-002","组播配置指向 239.255.255.250 端口 3702，内存 Probe 命中目标，撤销成员后无响应");
        }
        try (var pub = camera(new Camera("pub"))) {
            String url = services(pub).get(DEVICE);
            check(url.equals(pub.endpoint().toString()) && url.startsWith(ORIGIN+"/") && pub.localEndpoint().getPort()!=ORIGIN.getPort(),
                "advertised origin");
            check(text(soap(pub,url,INFO),DEVICE,"SerialNumber").equals("pub"),"published route");
        }
        try (var local = mount(new Camera("local"),Auth.OPEN,null,false,3750,null,null,null)) {
            check(local.localEndpoint().equals(local.endpoint()) && local.endpoint().getHost().equals("127.0.0.1"),"loopback default");
        }
        try (var invalid = mount(new Camera("invalid"),Auth.OPEN,URI.create("http://192.168.1.3:80"),false,3750,null,null,null)) {
            throw new AssertionError("cross-boundary publication accepted");
        } catch (IllegalArgumentException expected) {
            pass("DISCOVERY-010","声明地址对应服务可路由，缺省保留回环，跨网络边界发布被拒");
        }
    }

    /** Override only the body to supply a real SOAP Header to the mock transport. */
    private static final class HeaderRequest extends HttpExchange {
        final Exchange e;
        final byte[] payload;
        HeaderRequest(URI uri,String header) {
            e=new Exchange(uri,INFO);
            payload=xml(envelope(INFO).replace("<s:Body>",header+"<s:Body>"));
        }
        public InputStream getRequestBody(){ return new ByteArrayInputStream(payload); }
        public URI getRequestURI(){ return e.getRequestURI(); }
        public Headers getRequestHeaders(){ return e.headers; }
        public Headers getResponseHeaders(){ return e.response; }
        public OutputStream getResponseBody(){ return e.getResponseBody(); }
        public String getRequestMethod(){ return e.getRequestMethod(); }
        public int getResponseCode(){ return e.status; }
        public void sendResponseHeaders(int code,long length){ e.sendResponseHeaders(code,length); }
        public void close(){ e.close(); }
        public HttpContext getHttpContext(){ return e.getHttpContext(); }
        public InetSocketAddress getRemoteAddress(){ return e.getRemoteAddress(); }
        public InetSocketAddress getLocalAddress(){ return e.getLocalAddress(); }
        public String getProtocol(){ return e.getProtocol(); }
        public Object getAttribute(String key){ return e.getAttribute(key); }
        public void setAttribute(String key,Object value){ e.setAttribute(key,value); }
        public void setStreams(InputStream in,OutputStream out){ e.setStreams(in,out); }
        public HttpPrincipal getPrincipal(){ return e.getPrincipal(); }
    }

    private static void authentication() throws Exception {
        try (var s=mount(new Camera("D7"),Auth.WSSE_TOKEN,ORIGIN,false,3750,null,null,null)) {
            check(!call(s,DEVICE_PATH,INFO,401).text().contains("SerialNumber"),"private identity");
            check(!text(device(s,CLOCK),TYPES,"Year").isBlank(),"public clock");
            byte[] nonce=xml(UUID.randomUUID().toString());
            String created=Instant.now().toString();
            String token="<s:Header xmlns:w='"+WSSE+"' xmlns:u='"+WSU+"'><w:Security><w:UsernameToken>"
                +element("w:Username","fixture")+"<w:Password Type='"+DIGEST+"'>"+passwordDigest(nonce,created,"mock-pass")+"</w:Password>"
                +element("w:Nonce",Base64.getEncoder().encodeToString(nonce))+element("u:Created",created)
                +"</w:UsernameToken></w:Security></s:Header>";
            var authorized = new HeaderRequest(s.endpoint(),token);
            s.handle(authorized);
            check(authorized.e.status==200 && text(authorized.e.op(),DEVICE,"SerialNumber").equals("D7"),"UsernameToken");
            call(s,DEVICE_PATH,INFO,401);
            pass("DISCOVERY-007","校时公开，受保护身份在带正确 UsernameToken 时可读，匿名读取不泄露序列号");
        }
        try (var s=mount(new Camera("D8"),Auth.HTTP_DIGEST,ORIGIN,false,3750,null,null,null)) {
            var denied=call(s,DEVICE_PATH,INFO,401);
            var challenge=denied.response.getFirst("WWW-Authenticate");
            check(challenge.contains("algorithm=SHA-256") && !denied.text().contains("SerialNumber"),"Digest challenge");
            var request=new Exchange(s.endpoint(),INFO);
            request.headers.set("Authorization",DigestClientFixture.response(challenge,"mock-pass",s.endpoint()));
            s.handle(request);
            check(request.status==200 && text(request.op(),DEVICE,"SerialNumber").equals("D8"),"Digest authorization");
            pass("DISCOVERY-008","匿名读取获得 SHA-256 Digest 挑战，SDK 客户端按挑战授权后读取正确身份");
        }
    }

    private static int number(Element scope,String name) { return Integer.parseInt(text(scope,TYPES,name)); }

    private static void devices() throws Exception {
        var c=new Camera("D7");
        try (var s=camera(c); var peer=camera(new Camera("D8"))) {
            var info=device(s,INFO);
            var serial=text(info,DEVICE,"SerialNumber");
            check(serial.equals("D7") && text(info,DEVICE,"Model").equals("Model-D7")
                && !serial.equals(text(device(peer,INFO),DEVICE,"SerialNumber")),"model/serial");
            pass("DEVICE-001","双机设备信息按型号及序列号区分");
            var urls=services(s);
            check(urls.keySet().equals(Set.of(DEVICE,MEDIA,MEDIA2,PTZ,EVENTS,IMAGING)) &&
                new HashSet<>(urls.values()).size()==urls.size(),"service directory");
            pass("DEVICE-002","GetServices 返回相互独立的六条扩展服务地址，未启用录像服务");
            var all=device(s,"<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>");
            var media=device(s,"<tds:GetCapabilities><tds:Category>Media</tds:Category></tds:GetCapabilities>");
            check(text(media,TYPES,"XAddr").equals(urls.get(MEDIA)) && all(media,TYPES,"XAddr").size()==1,"Media category");
            for (var entry:Map.of("Device",DEVICE,"Events",EVENTS,"Media",MEDIA,"PTZ",PTZ,"Imaging",IMAGING).entrySet()) {
                String addr=text(first(all,TYPES,entry.getKey()),TYPES,"XAddr");
                check(addr.equals(urls.get(entry.getValue())),"service XAddr");
                soap(s,addr,switch(entry.getKey()) {
                    case "Device" -> INFO;
                    case "Events" -> "<tev:GetEventProperties/>";
                    case "Media" -> "<trt:GetProfiles/>";
                    case "PTZ" -> "<tptz:GetNodes/>";
                    default -> "<timg:GetOptions><timg:VideoSourceToken>C1</timg:VideoSourceToken></timg:GetOptions>";
                });
            }
            pass("DEVICE-003","Media 与 All 分类对应服务目录，逐个将 SOAP 请求分发到声明地址");
            var utc=first(device(s,CLOCK),TYPES,"UTCDateTime");
            Instant parsed=LocalDateTime.of(number(utc,"Year"),number(utc,"Month"),number(utc,"Day"),
                number(utc,"Hour"),number(utc,"Minute"),number(utc,"Second")).toInstant(ZoneOffset.UTC);
            check(Duration.between(parsed,Instant.now()).abs().compareTo(Duration.ofSeconds(10))<0,"UTC drift");
            var nic=first(device(s,NETWORK),DEVICE,"NetworkInterfaces");
            check(nic.getAttribute("token").equals("eth0") && text(nic,TYPES,"Enabled").equals("true") &&
                text(nic,TYPES,"Address").equals(c.network.address()) && text(nic,TYPES,"HwAddress").equals(c.network.mac()),"virtual NIC");
            pass("DEVICE-006","虚拟网卡令牌、启用状态、地址与 MAC 和 Mock 设备模板一致");
            String set="<tds:SetNetworkInterfaces><tds:InterfaceToken>eth0</tds:InterfaceToken><tds:NetworkInterface>"
                +"<tt:IPv4><tt:Manual><tt:Address>192.168.1.28</tt:Address><tt:PrefixLength>24</tt:PrefixLength>"
                +"</tt:Manual><tt:DHCP>false</tt:DHCP></tt:IPv4></tds:NetworkInterface></tds:SetNetworkInterfaces>";
            check(text(device(s,set),DEVICE,"RebootNeeded").equals("false"),"immediate write");
            call(s,DEVICE_PATH,set.replace("eth0","eth1"),400);
            call(s,DEVICE_PATH,set.replace("192.168.1.28","127.0.0.1"),400);
            check(text(device(s,NETWORK),TYPES,"Address").equals("192.168.1.28"),"invalid update changed interface");
            pass("DEVICE-007","合法地址即时生效，错误令牌和非法回环地址均不覆盖已写配置");
            c.request=new Exchange(s.endpoint(),"<tds:SystemReboot/>");
            s.handle(c.request);
            check(c.rebooted && c.request.status==200 && c.request.closed,"callback before response");
            s.close();
            call(s,DEVICE_PATH,CLOCK,404);
            pass("DEVICE-004","UTC 各字段可解析且偏差小于十秒，退役后校时请求不可达");
            call(s,DEVICE_PATH,INFO,404);
            try (var next=camera(c)) {
                check(text(device(next,INFO),DEVICE,"SerialNumber").equals(serial) &&
                    next.endpoint().equals(s.endpoint()),"rebound identity");
                pass("DEVICE-005","运行、停止及恢复时分别核对身份响应、旧路由失效与新实例身份");
                check(text(device(next,NETWORK),TYPES,"Address").equals("192.168.1.28") &&
                    text(device(peer,NETWORK),TYPES,"Address").equals("192.168.1.7"),"persistent NIC and peer isolation");
                call(s,DEVICE_PATH,INFO,404);
                pass("DEVICE-008","SystemReboot 先应答后回调，Mock 重绑保留网络配置，旧实例失效且对照机不变");
            }
        }
        for(int round=0;round<2;round++) {
            Map<OnvifServer,String> cohort=new LinkedHashMap<>();
            try {
                for(int i=0;i<32;i++) {
                    String serial="batch"+i;
                    var s=camera(new Camera(serial));
                    cohort.put(s,serial);
                    match(s,DISCOVERY,"Probe","","urn:uuid:"+identity("lab",serial));
                }
                for(int poll=0;poll<3;poll++) for(var entry:cohort.entrySet())
                    check(text(device(entry.getKey(),INFO),DEVICE,"SerialNumber").equals(entry.getValue()),
                        "round "+round+" poll "+poll+" device "+entry.getValue());
            } finally { cohort.keySet().forEach(OnvifServer::close); }
            check(mounted.isEmpty(),"batch route leak");
        }
        pass("DEVICE-009","连续两批各构造 32 台内存设备，逐台匹配 Probe 后轮询三次身份，批次结束释放路由");
    }

    public static void main(String[] args) throws Exception {
        passed.clear();
        try {
            discovery();
            authentication();
            devices();
            OnvifMediaContracts.verify();
            OnvifReplayContracts.verify();
            OnvifControlContracts.verify();
            check(passed.size()==64 && mounted.isEmpty(),"incomplete ONVIF coverage or retained routes");
        } finally { List.copyOf(mounted.values()).forEach(OnvifServer::close); }
    }
}
