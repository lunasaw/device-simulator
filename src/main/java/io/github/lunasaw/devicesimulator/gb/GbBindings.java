package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.Binding;
import io.github.lunasaw.devicesimulator.core.DevicePort;

import java.util.*;

/** Explicit deployment groups only. Each upper has its own transport, dialogs and subscription filters. */
public final class GbBindings implements Binding {
    private final Map<String,GbBinding> bindings=new LinkedHashMap<>();

    private GbBindings() {}

    public static List<String> targets(Properties config,String primary) {
        String extra=config.getProperty("gb."+primary+".additionalTargets");
        if(extra==null) return List.of(primary);
        var all=new ArrayList<String>();
        all.add(primary);
        all.addAll(List.of(extra.strip().split("\\s*,\\s*",-1)));
        if(all.size()>4 || new HashSet<>(all).size()!=all.size())
            throw new IllegalArgumentException("duplicate or excessive GB targets");
        return List.copyOf(all);
    }

    public static void validate(Properties config,String primary) {
        List<String> names=targets(config,primary);
        if(names.size()==1) return;
        var addresses=new HashSet<String>();
        var ids=new HashSet<String>();
        var zones=new HashSet<java.time.ZoneId>();
        for(String name:names) {
            var policy=new GbSettings(config,name);
            zones.add(policy.zone);
            if(!addresses.add(policy.host+":"+policy.port) || !ids.add(policy.serverId) || zones.size()>1 ||
                    !name.equals(primary) && targets(config,name).size()>1)
                throw new IllegalArgumentException("GB targets need distinct endpoints and IDs, one time zone and no nesting");
        }
    }

    public static Binding open(DevicePort device,Properties config,String primary) {
        var group=new GbBindings();
        try {
            GbPlan plan=null;
            for(String name:targets(config,primary)) {
                var binding=new GbBinding(device,config,name,plan);
                group.bindings.put(name,binding);
                plan=binding.plan();
            }
            return group.bindings.size()==1?group.bindings.get(primary):group;
        } catch(RuntimeException failure) {
            group.close();
            throw failure;
        }
    }

    @Override public ObjectNode snapshot() {
        var rows=new LinkedHashMap<String,ObjectNode>();
        bindings.forEach((name,b)->rows.put(name,b.snapshot()));
        var out=rows.values().iterator().next().deepCopy();
        var children=out.putObject("bindings");
        rows.forEach(children::set);
        for(String key:List.of("requests","successes","failures","timeouts","reconnects","registrationFailures",
                               "inFlight","subscriptions","remoteUnconfirmed"))
            out.put(key,rows.values().stream().mapToLong(r->r.path(key).asLong()).sum());
        for(String key:List.of("registered","heartbeatFresh","heartbeatPaused"))
            out.put(key,rows.values().stream().allMatch(r->r.path(key).asBoolean()));
        out.put("onlineMs",rows.values().stream().mapToLong(r->r.path("onlineMs").asLong()).min().orElse(0));
        if(rows.values().stream().allMatch(r->r.hasNonNull("heartbeatRttMs")))
            out.put("heartbeatRttMs",rows.values().stream().mapToLong(r->r.path("heartbeatRttMs").asLong()).max().orElseThrow());
        else out.putNull("heartbeatRttMs");
        var states=rows.values().stream().map(r->r.path("state").asText()).toList();
        for(String state:List.of("unconfirmed","rejected","reconnecting","unregistering","registering","unregistered","registered")) {
            if(states.contains(state)) { out.put("state",state); break; }
        }
        return out;
    }

    @Override public void register() { bindings.values().forEach(GbBinding::register); }
    @Override public void unregister() { bindings.values().forEach(GbBinding::unregister); }
    @Override public void pauseHeartbeat(boolean pause) { bindings.values().forEach(b->b.pauseHeartbeat(pause)); }
    @Override public void changed(String kind,String channel) { bindings.values().forEach(b->b.changed(kind,channel)); }
    @Override public void close() { stop(false); }
    @Override public void powerLoss() { stop(true); }

    private void stop(boolean loss) {
        RuntimeException failure=null;
        for(var binding:bindings.values()) try {
            if(loss) binding.powerLoss(); else binding.close();
        } catch(RuntimeException e) { failure=e; }
        if(failure!=null) throw failure;
    }
}
