package lab.stocksip;
import io.github.lunasaw.gbproxy.server.config.EnableSipServer;
import io.github.lunasaw.gbproxy.server.api.DeviceLifecycleListener;
import io.github.lunasaw.gbproxy.server.api.DeviceNotifyListener;
import io.github.lunasaw.gbproxy.server.transmit.request.register.RegisterInfo;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import io.github.lunasaw.gbproxy.server.transmit.cmd.DeviceSessionCache;
import io.github.lunasaw.gb28181.common.entity.notify.DeviceKeepLiveNotify;
import io.github.lunasaw.sip.common.entity.*;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import gov.nist.javax.sip.message.SIPRequest;
import org.springframework.context.annotation.*;
import org.springframework.boot.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import io.github.lunasaw.sip.common.layer.SipLayer;
import io.github.lunasaw.sip.common.transmit.CustomerSipListener;
import java.util.concurrent.*;
import java.util.Scanner;
import java.util.HashSet;
import java.lang.management.*;
import javax.management.NotificationEmitter;
import javax.management.openmbean.CompositeData;
import com.sun.management.GarbageCollectionNotificationInfo;
import io.github.lunasaw.sip.common.transmit.event.response.SipResponseProcessor;
import javax.sip.ResponseEvent;
import javax.sip.header.CallIdHeader;
import javax.sip.header.CSeqHeader;
import io.github.lunasaw.gb28181.common.entity.enums.StreamModeEnum;
import io.github.lunasaw.gbproxy.server.transmit.cmd.ServerCommandSender;
import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerSessionEvent;
import org.springframework.context.event.EventListener;
import java.util.concurrent.atomic.*;

@Configuration(proxyBeanMethods=false)
@EnableSipServer
public class CombinedPointplayServer {
 static final int PORT = "acceptance".equals(System.getenv("POINTPLAY_PROFILE")) ? 25060 : 25112;
 static final String IP="127.0.0.1", ID="34020000002000000001";
 public static void main(String[] ignored) {
  if(System.getenv("STOCK_SIP_FIXTURE_PASSWORD")==null || System.getenv("STOCK_SIP_FIXTURE_PASSWORD").length()<12) throw new IllegalArgumentException("local fixture password required");
  new SpringApplicationBuilder(CombinedPointplayServer.class).web(WebApplicationType.NONE).run(
    "--sip.server.enabled=true", "--sip.server.ip="+IP, "--sip.server.port="+PORT, "--sip.server.server-id="+ID,
    "--sip.server.domain=34020000", "--sip.server.realm=34020000", "--sip.server.enable-udp=true", "--sip.server.enable-tcp=false",
    "--sip.server.max-devices=20000", "--sip.common.time-sync.enabled=false", "--logging.level.root=WARN");
 }
 @Primary
 static final class Business implements ServerDeviceSupplier,DeviceSessionCache,DeviceLifecycleListener,DeviceNotifyListener {
  private final ConcurrentHashMap<String,ToDevice> sessions=new ConcurrentHashMap<>();
  private volatile FromDevice identity=FromDevice.getInstance(ID,IP,PORT);
  private final LongAdder registered=new LongAdder(), challenged=new LongAdder(), offline=new LongAdder(), online=new LongAdder(), heartbeat=new LongAdder();
  public Device getDevice(String id){return getToDevice(id);}
  public ToDevice getToDevice(String id){return sessions.get(id);}
  public FromDevice getServerFromDevice(){return identity;}
  public void setServerFromDevice(FromDevice dev){identity=dev;}
  public boolean authenticate(String id,SIPRequest req){
    return IP.equals(req.getRemoteAddress().getHostAddress()) && id.matches("3402000000132[0-9]{7}")
      && DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(req,System.getenv("STOCK_SIP_FIXTURE_PASSWORD"));
  }
  public void onDeviceRegister(String id,RegisterInfo info){
   if(IP.equals(info.getRemoteIp())){
    sessions.put(id,ToDevice.getInstance(id,info.getRemoteIp(),info.getRemotePort(),info.getTransport()));
    registered.increment();
   }
  }
  public void onRegisterChallenge(String id){challenged.increment();}
  public void onDeviceOnline(String id,SipTransaction txn){online.increment();}
  public void onDeviceOffline(String id,RegisterInfo info,SipTransaction txn){sessions.remove(id);offline.increment();}
  public void onKeepalive(String id,DeviceKeepLiveNotify evt){heartbeat.increment();}
  @EventListener public void sessionEvent(ServerSessionEvent event) {
    System.out.printf("POINTAPP event=%s call=%s nano=%d state=%s%n",
     event.getType(), event.getCallId(), System.nanoTime(), DialogRegistry.get(event.getCallId())!=null);
  }
  @Bean ApplicationRunner metrics(Business b,SipLayer layer,ServerCommandSender sender){
   return ignored -> {
    var nativeListener = CustomerSipListener.getInstance();
    nativeListener.addResponseProcessor("BYE", new SipResponseProcessor() {
      public String getMethod() {return "BYE";}
      public void process(ResponseEvent event) {
        var response=event.getResponse();
        int code=response.getStatusCode();
        var tx=event.getClientTransaction();
        if (code>=200 && tx!=null) {
          System.out.printf("POINTAPP bye_response call=%s cseq=%d code=%d nano=%d%n",
            ((CallIdHeader)response.getHeader(CallIdHeader.NAME)).getCallId(),
            ((CSeqHeader)response.getHeader(CSeqHeader.NAME)).getSeqNumber(),code,System.nanoTime());
        }
      }
    });
    layer.setSipListener(nativeListener);
    var gc = ManagementFactory.getGarbageCollectorMXBeans();
    var heapNames = new HashSet<String>();
    for (var pool:ManagementFactory.getMemoryPoolMXBeans())
      if (pool.getType() == MemoryType.HEAP) heapNames.add(pool.getName());
    var latestPostGcHeap = new AtomicLong(-1);
    for (var collector: gc) if (collector instanceof NotificationEmitter emitter) {
      emitter.addNotificationListener((notification, unused) -> {
        if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) return;
        var info=GarbageCollectionNotificationInfo.from((CompositeData)notification.getUserData());
        var after = info.getGcInfo().getMemoryUsageAfterGc();
        latestPostGcHeap.set(after.entrySet().stream().filter(x->heapNames.contains(x.getKey())).mapToLong(x->x.getValue().getUsed()).sum());
      },null,null);
    }
    layer.addListeningPoint(IP,PORT,false);
    Thread t=new Thread(()->{
     try {while(true){
      System.out.printf("STOCK_SIP t=%d sessions=%d register=%d challenge=%d online=%d offline=%d keepalive=%d%n",
       System.currentTimeMillis(),b.sessions.size(),b.registered.sum(),b.challenged.sum(),b.online.sum(),b.offline.sum(),b.heartbeat.sum());
      var hm=ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
      var cpu=(com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();
      System.out.printf("POINTAPP resource nano=%d cpu_ns=%d heap_used=%d heap_committed=%d heap_post_gc=%d gc_count=%d gc_ms=%d dialogs=%d%n",
        System.nanoTime(),cpu.getProcessCpuTime(),hm.getUsed(),hm.getCommitted(),latestPostGcHeap.get(),
        gc.stream().mapToLong(x->Math.max(0,x.getCollectionCount())).sum(),
        gc.stream().mapToLong(x->Math.max(0,x.getCollectionTime())).sum(),DialogRegistry.size());
      Thread.sleep(5000);
     }}catch(InterruptedException stop){Thread.currentThread().interrupt();}
    },"stock-sip-metrics"); t.setDaemon(true);t.start();
    Thread commands = new Thread(() -> {
      try (Scanner scan = new Scanner(System.in)) {
        while (scan.hasNextLine()) {
          String[] cmd=scan.nextLine().split(" ",2);
          if(cmd.length!=2) continue;
          try {
           long ns=System.nanoTime();
           String call=switch(cmd[0]) {
             case "invite" -> {
               if(!cmd[1].matches("3402000000132[0-9]{7}") || !b.sessions.containsKey(cmd[1])) throw new IllegalArgumentException();
               yield sender.deviceInvitePlay(cmd[1],"127.0.0.1",25113,StreamModeEnum.UDP);
             }
             case "bye" -> sender.deviceBye(cmd[1]);
             case "check" -> {
               var dialog=DialogRegistry.get(cmd[1]);
               System.out.printf("POINTAPP check call=%s remaining=%s nano=%d%n",cmd[1],dialog!=null,System.nanoTime());
               yield null;
             }
             default -> null;
           };
           if(call!=null) System.out.printf("POINTAPP sent kind=%s call=%s nano=%d%n",cmd[0],call,ns);
          } catch(Exception e) {System.out.println("POINTAPP error "+cmd[0]+" "+e.getClass().getSimpleName()+" "+e.getMessage());}
        }
      }
    },"pointplay-fixture");
    commands.setDaemon(true); commands.start();
   };
  }
 }
}
