package io.github.lunasaw.devicesimulator.nativeprobe;

import io.github.lunasaw.gbproxy.client.config.EnableSipClient;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientRegisterChallengeEvent;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientRegisterFailureEvent;
import io.github.lunasaw.gbproxy.client.eventbus.event.ClientRegisterSuccessEvent;
import io.github.lunasaw.gbproxy.client.transmit.cmd.ClientCommandSender;
import io.github.lunasaw.gbproxy.client.transmit.response.register.ClientRegisterResponseProcessor;
import io.github.lunasaw.sip.common.entity.Device;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.layer.SipLayer;
import io.github.lunasaw.sip.common.service.ClientDeviceSupplier;
import io.github.lunasaw.sip.common.transmit.CustomerSipListener;
import io.github.lunasaw.sip.common.transmit.SipMessageTransmitter;
import io.github.lunasaw.sip.common.transmit.event.response.SipResponseProcessor;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;

import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

import javax.sip.ResponseEvent;
import javax.sip.header.ExpiresHeader;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Drives the released client and observes its callbacks. Never receives/encodes SIP or routes its transactions. */
public final class NativeGbClientBaseline {
    static final String LOOPBACK="127.0.0.1", PLATFORM="34020000002000000001";
    static final String A="34020000001320000001",B="34020000001320000002";
    static final int REGISTER_EXPIRY=120;
    @Configuration(proxyBeanMethods=false)
    @EnableSipClient
    static class Sdk { }

    public static void main(String[] args) {
        try { run(args); }
        catch(Throwable error) { error.printStackTrace(); System.exit(2); }
        // JAIN or Spring may maintain non-daemon worker pools even after close; the harness uses a dedicated JVM.
        System.exit(0);
    }

    private static void run(String[] args) throws Exception {
        if(args.length!=4 || !args[0].matches("public|stateful-first|public-zero|stateful-zero"))
            throw new IllegalArgumentException("Usage: <public|stateful-first|public-zero|stateful-zero> <1|2> <local SIP port> <loopback registrar SIP port>");
        var mode=args[0];
        int count=Integer.parseInt(args[1]), local=port(args[2]), remote=port(args[3]);
        if(count<1 || count>2 || local==remote) throw new IllegalArgumentException("Only distinct local ports and 1 or 2 fixtures");
        int expiry=mode.endsWith("zero")?0:REGISTER_EXPIRY;
        var a=FromDevice.getInstance(A,LOOPBACK,local);
        var b=FromDevice.getInstance(B,LOOPBACK,local);
        var platform=ToDevice.getInstance(PLATFORM,LOOPBACK,remote);
        platform.setPassword("synthetic-native-fixture-A");
        var holder=new FixedSingleDeviceSupplier(a,platform);
        var listener=CustomerSipListener.getInstance();
        var callbacks=new CountDownLatch(count);
        var challengeCount=new AtomicInteger();
        var final2xx=new AtomicInteger();
        var finalError=new AtomicInteger();
        var txnPresent=new AtomicInteger();
        var observed401=new AtomicInteger();
        var observe=new SipResponseProcessor() {
            @Override public String getMethod() { return "REGISTER"; }
            @Override public void process(ResponseEvent e) {
                int status=e.getResponse().getStatusCode();
                if(status==401) {
                    observed401.incrementAndGet();
                    var txn=e.getClientTransaction();
                    if(txn!=null) txnPresent.incrementAndGet();
                    var ex=txn==null?null:(ExpiresHeader)txn.getRequest().getHeader(ExpiresHeader.NAME);
                    System.out.printf("SDK_REGISTER_401 originalJainTransaction=%b originalExpires=%s%n",
                            txn!=null,ex==null?"unavailable":ex.getExpires());
                }
            }
        };
        requireJar(ClientCommandSender.class,"gb28181-client-1.8.10.jar");
        requireJar(ClientRegisterResponseProcessor.class,"gb28181-client-1.8.10.jar");
        requireJar(SipLayer.class,"sip-common-1.8.10.jar");
        try(var context=new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated-fixture",
                    Map.of("sip.common.time-sync.enabled",false,"sip.common.time-sync.ntp-server",LOOPBACK)));
            context.registerBean(ClientDeviceSupplier.class,()->holder, definition->definition.setPrimary(true));
            context.register(Sdk.class);
            context.addApplicationListener(event->{
                if(event instanceof ClientRegisterChallengeEvent challenge) {
                    challengeCount.incrementAndGet();
                    System.out.println("SDK_REGISTER_CHALLENGE eventUser="+challenge.getUserId());
                } else if(event instanceof ClientRegisterSuccessEvent success) {
                    final2xx.incrementAndGet(); callbacks.countDown();
                    System.out.println("SDK_REGISTER_SUCCESS eventUser="+success.getUserId());
                } else if(event instanceof ClientRegisterFailureEvent failure) {
                    finalError.incrementAndGet(); callbacks.countDown();
                    System.out.printf("SDK_REGISTER_FAILURE eventUser=%s status=%d%n",failure.getUserId(),failure.getStatusCode());
                }
            });
            context.refresh();
            if(context.getBean(ClientDeviceSupplier.class)!=holder)
                throw new IllegalStateException("Expected documented application-side fixture supplier");
            if(listener.getResponseProcessors("REGISTER").stream().noneMatch(ClientRegisterResponseProcessor.class::isInstance))
                throw new IllegalStateException("Native REGISTER response processor is not installed");
            listener.addResponseProcessor("REGISTER",observe);
            var layer=context.getBean(SipLayer.class);
            layer.addListeningPoint(LOOPBACK,local,listener,false);
            var udp=SipLayer.getUdpSipProvider(LOOPBACK);
            if(udp==null || udp.getListeningPoint("UDP").getPort()!=local)
                throw new IllegalStateException("Native UDP provider did not bind");
            System.out.printf("SDK_PROVIDER module=gb28181-client-1.8.10 listener=%s processors=%d%n",
                    listener.getClass().getSimpleName(),listener.getResponseProcessors("REGISTER").size());
            for(var device:count==2?new FromDevice[]{a,b}:new FromDevice[]{a}) {
                String call;
                if(mode.startsWith("stateful")) {
                    call=SipRequestBuilderFactory.getRegisterBuilder().getClass().getSimpleName()+"-"+device.getUserId()+"@localhost";
                    var request=SipRequestBuilderFactory.createRegisterRequest(device,platform,expiry,call);
                    SipMessageTransmitter.transmitStateful(LOOPBACK,request);
                } else {
                    call=expiry==0?ClientCommandSender.sendUnregisterCommand(device,platform)
                            :ClientCommandSender.sendRegisterCommand(device,platform,expiry);
                }
                System.out.printf("SDK_SEND mode=%s fixture=%s callId=%s requestedExpires=%d%n",
                        mode,device.getUserId(),call,expiry);
            }
            boolean finalized=callbacks.await(4,TimeUnit.SECONDS);
            Thread.sleep(120);
            System.out.printf("SDK_RESULT mode=%s requested=%d requestedExpires=%d first401=%d withJainTransaction=%d "
                    +"publishedChallenge=%d sdkSuccess=%d sdkFailure=%d finalized=%s%n",mode,count,expiry,observed401.get(),
                    txnPresent.get(),challengeCount.get(),final2xx.get(),finalError.get(),finalized);
            listener.removeResponseProcessor("REGISTER",observe);
            layer.removeListeningPoint(LOOPBACK,local);
        }
    }

    static int port(String text) {
        int result=Integer.parseInt(text);
        if(result<1024 || result>65535) throw new IllegalArgumentException("Only isolated unprivileged local ports");
        return result;
    }
    static void requireJar(Class<?> type,String expected) throws Exception {
        var actual=Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).getFileName().toString();
        if(!expected.equals(actual)) throw new IllegalStateException("Unexpected SDK binary "+actual);
    }

    private static final class FixedSingleDeviceSupplier implements ClientDeviceSupplier {
        final FromDevice from;
        final ToDevice platform;
        FixedSingleDeviceSupplier(FromDevice from,ToDevice platform) { this.from=from; this.platform=platform; }
        public FromDevice getClientFromDevice() { return from; }
        public void setClientFromDevice(FromDevice unused) { throw new UnsupportedOperationException("Fixture identity is fixed"); }
        public Device getDevice(String id) { return PLATFORM.equals(id)?platform:null; }
    }
}
