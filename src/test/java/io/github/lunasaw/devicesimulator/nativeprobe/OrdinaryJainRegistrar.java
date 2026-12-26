package io.github.lunasaw.devicesimulator.nativeprobe;

import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;

import javax.sip.*;
import javax.sip.address.SipURI;
import javax.sip.header.*;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import static io.github.lunasaw.devicesimulator.nativeprobe.NativeGbClientBaseline.*;

/** Independent standards-normal Digest registrar with per-device accounts. Stock JAIN SIP server transactions. */
public final class OrdinaryJainRegistrar implements SipListener {
    private final Map<String,String> passwords=Map.of(A,"synthetic-native-fixture-A",B,"synthetic-native-fixture-B");
    private final Map<String,Challenge> challenges=new ConcurrentHashMap<>();
    private final Map<String,Integer> active=new ConcurrentHashMap<>();
    private final SipProvider provider;
    private final SipFactory factory;
    private record Challenge(String identity,String nonce,int expires) {}

    private OrdinaryJainRegistrar(SipProvider provider,SipFactory factory) {
        this.provider=provider; this.factory=factory;
    }

    public static void main(String[] args) throws Exception {
        if(args.length!=1) throw new IllegalArgumentException("One isolated loopback SIP port required");
        int port=port(args[0]);
        var factory=SipFactory.getInstance();
        factory.setPathName("gov.nist");
        var properties=new Properties();
        properties.setProperty("javax.sip.STACK_NAME","native-ordinary-peer");
        properties.setProperty("javax.sip.IP_ADDRESS",LOOPBACK);
        properties.setProperty("gov.nist.javax.sip.TRACE_LEVEL","0");
        var stack=factory.createSipStack(properties);
        var point=stack.createListeningPoint(LOOPBACK,port,ListeningPoint.UDP);
        var provider=stack.createSipProvider(point);
        var peer=new OrdinaryJainRegistrar(provider,factory);
        provider.addSipListener(peer);
        stack.start();
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            System.out.printf("PEER_FINAL active=%d%n",peer.active.size());
            stack.stop();
        }));
        System.out.println("PEER_READY "+port);
        new java.util.concurrent.CountDownLatch(1).await();
    }

    @Override public void processRequest(RequestEvent event) {
        try {
            var request=event.getRequest();
            var txn=event.getServerTransaction();
            if(txn==null) txn=provider.getNewServerTransaction(request);
            var messages=factory.createMessageFactory();
            if(!Request.REGISTER.equals(request.getMethod())) {
                txn.sendResponse(messages.createResponse(Response.METHOD_NOT_ALLOWED,request));
                return;
            }
            var from=(FromHeader)request.getHeader(FromHeader.NAME);
            var identity=((SipURI)from.getAddress().getURI()).getUser();
            var call=((CallIdHeader)request.getHeader(CallIdHeader.NAME)).getCallId();
            int expiry=request.getExpires().getExpires();
            var authorization=(AuthorizationHeader)request.getHeader(AuthorizationHeader.NAME);
            if(!passwords.containsKey(identity)) {
                txn.sendResponse(messages.createResponse(Response.FORBIDDEN,request));
                return;
            }
            if(authorization==null) {
                // Ordinary MD5 Digest challenge, bound to the challenge transaction's logical registration attempt.
                var pending=new Challenge(identity,UUID.randomUUID().toString(),expiry);
                challenges.put(call,pending);
                var authenticate=factory.createHeaderFactory().createWWWAuthenticateHeader("Digest");
                authenticate.setAlgorithm("MD5"); authenticate.setRealm("gb-native-loopback");
                authenticate.setNonce(pending.nonce());
                var reply=messages.createResponse(Response.UNAUTHORIZED,request);
                reply.addHeader(authenticate);
                txn.sendResponse(reply);
                System.out.printf("PEER_CHALLENGE fixture=%s callId=%s expires=%d%n",identity,call,expiry);
                return;
            }
            var prior=challenges.get(call);
            boolean sameIdentity=prior!=null && identity.equals(prior.identity());
            boolean rightNonce=prior!=null && prior.nonce().equals(authorization.getNonce());
            boolean loginMatches=identity.equals(authorization.getUsername());
            boolean digestUriMatches=authorization.getURI()!=null
                    && authorization.getURI().toString().equals(request.getRequestURI().toString());
            boolean digestValid=loginMatches && digestUriMatches
                    && DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(request,passwords.get(identity));
            boolean accepted=sameIdentity && rightNonce && digestValid;
            int status=accepted?Response.OK:Response.FORBIDDEN;
            if(accepted) {
                challenges.remove(call,prior);
                if(expiry==0) active.remove(identity); else active.put(identity,expiry);
            }
            var reply=messages.createResponse(status,request);
            if(accepted) reply.setExpires(factory.createHeaderFactory().createExpiresHeader(expiry));
            txn.sendResponse(reply);
            System.out.printf("PEER_RETRY callId=%s originalFixture=%s actualFixture=%s digestUser=%s "
                    +"sameFixture=%b rightNonce=%b digestUriMatches=%b loginMatches=%b digestValid=%b originalExpires=%s expires=%d status=%d active=%d%n",
                    call,prior==null?"missing":prior.identity(),identity,authorization.getUsername(),
                    sameIdentity,rightNonce,digestUriMatches,loginMatches,digestValid,
                    prior==null?"unavailable":prior.expires(),expiry,status,active.size());
        } catch(Exception e) { System.err.println("PEER_ERROR "+e.getClass().getSimpleName()); }
    }

    @Override public void processResponse(ResponseEvent ignored) {}
    @Override public void processTimeout(TimeoutEvent ignored) {}
    @Override public void processIOException(IOExceptionEvent ignored) {}
    @Override public void processTransactionTerminated(TransactionTerminatedEvent ignored) {}
    @Override public void processDialogTerminated(DialogTerminatedEvent ignored) {}
}
