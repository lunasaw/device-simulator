package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static io.github.lunasaw.devicesimulator.core.Inputs.obj;

final class Metrics {
    private static void add(ObjectNode m,String k,long value) { m.put(k,m.path(k).asLong()+value); }
    static ObjectNode sum(ArrayNode list,boolean filtered) {
        ObjectNode m=obj().put("target",list.size()).put("initialized",list.size()).put("windowMs",1000);
        for(String k:("started stopped failed anomalous registered heartbeatFresh onvifReady gbDevices onvifDevices " +
                "registrationFailures reconnects requests successes failures timeouts activeLive activePlayback " +
                "activeDownload activeTalk kbps bytesSent packets subscriptions activeAlarms recording inFlight " +
                "unreleased remoteUnconfirmed").split(" ")) m.put(k,0);
        boolean unknownSubscriptions=false,unobserved=false;
        for(JsonNode d:list) {
            JsonNode gb=d.path("gb"),onvif=d.path("onvif"),media=d.path("media");
            boolean anomaly=d.hasNonNull("error") || !d.path("faults").isEmpty();
            boolean running=d.path("state").asText().equals("running");
            if(d.has("gbTarget")) add(m,"gbDevices",1);
            if(d.has("onvifTarget")) add(m,"onvifDevices",1);
            if(running) add(m,"started",1);
            if(d.path("state").asText().equals("stopped")) add(m,"stopped",1);
            if(d.path("state").asText().equals("stopping")) add(m,"unreleased",1);
            if(d.hasNonNull("error")) add(m,"failed",1);
            for(String k:List.of("registered","heartbeatFresh")) if(running && gb.path(k).asBoolean()) add(m,k,1);
            if(running && onvif.path("ready").asBoolean()) { add(m,"onvifReady",1); unobserved=true; }
            if(media.path("storage").path("fault").asBoolean()) anomaly=true;
            for(var binding:List.of(gb,onvif)) {
                for(String k:"registrationFailures reconnects requests successes failures timeouts subscriptions inFlight remoteUnconfirmed".split(" "))
                    add(m,k,binding.path(k).asLong());
                if(binding.isObject()&&!binding.hasNonNull("subscriptions")) unknownSubscriptions=true;
            }
            if(Set.of("rejected","unconfirmed","reconnecting").contains(gb.path("state").asText())) anomaly=true;
            for(JsonNode c:d.path("channels")) {
                if(running&&!c.path("online").asBoolean()) anomaly=true;
                for(JsonNode a:c.path("alarms")) if("active".equals(a.path("state").asText())) add(m,"activeAlarms",1);
            }
            for(JsonNode task:media.path("recordingTasks")) if(task.path("status").asText().equals("recording")) add(m,"recording",1);
            for(JsonNode s:media.path("sessions")) {
                if(filtered) for(String k:List.of("bytesSent","packets")) add(m,k,s.path(k).asLong());
                if(!s.path("active").asBoolean()) continue;
                String kind=s.path("kind").asText();
                add(m,"active"+Character.toUpperCase(kind.charAt(0))+kind.substring(1),1);
                add(m,"kbps",s.path("kbps").asLong());
                if(!running) add(m,"unreleased",1);
            }
            if(!filtered) for(String k:List.of("bytesSent","packets")) add(m,k,media.path(k).asLong());
            if(anomaly) add(m,"anomalous",1);
            ((ObjectNode)d).put("anomaly",anomaly);
        }
        if(unobserved) {
            m.put("gbTimeouts",m.path("timeouts").asLong()).put("gbInFlight",m.path("inFlight").asLong());
            m.putNull("timeouts").putNull("inFlight");
        }
        if(unknownSubscriptions) m.putNull("subscriptions");
        return m.putNull("receiverPackets").putNull("decodedFrames").putNull("platformDisplayed");
    }
}
