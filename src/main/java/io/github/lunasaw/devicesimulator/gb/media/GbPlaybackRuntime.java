package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.devicesimulator.gb.GbEngine;
import java.io.IOException;
import java.util.function.Function;

/** Optional startup owner of a single, fixed IPv4 loopback fixture provider. */
public final class GbPlaybackRuntime implements AutoCloseable {
    private final Settings settings;
    private final LocalPsFixtureProvider provider;

    record Settings(int sip,int rtpReceiver,int rtpSource) {}

    public static GbPlaybackRuntime prepare(Function<String,String> environment,String singleSip,String shardedSip)
            throws IOException,InterruptedException {
        var settings=settings(environment,singleSip,shardedSip);
        return settings==null?null:new GbPlaybackRuntime(settings,
                LocalPsFixtureProvider.prepare(settings.rtpReceiver,settings.rtpSource));
    }

    static Settings settings(Function<String,String> environment,String singleSip,String shardedSip) {
        var enabled=environment.apply("DS_GB_PLAYBACK_ENABLED");
        if(enabled==null || enabled.equals("false")) return null;
        if(!enabled.equals("true")) throw new IllegalArgumentException("DS_GB_PLAYBACK_ENABLED must be true or false");
        if(shardedSip!=null || singleSip==null) throw new IllegalArgumentException("GB playback requires one local SIP peer");
        int sip=port(singleSip);
        int receiver=port(environment.apply("DS_GB_PLAYBACK_RTP_RECEIVER_PORT"));
        int source=port(environment.apply("DS_GB_PLAYBACK_RTP_SOURCE_PORT"));
        if(sip==receiver || sip==source || receiver==source)
            throw new IllegalArgumentException("GB playback needs three distinct local ports");
        return new Settings(sip,receiver,source);
    }

    private GbPlaybackRuntime(Settings settings,LocalPsFixtureProvider provider) {
        this.settings=settings;
        this.provider=provider;
    }

    private static int port(String value) {
        if(value==null || !value.matches("[0-9]{1,5}"))
            throw new IllegalArgumentException("GB playback ports must be numeric and explicit");
        int port=Integer.parseInt(value);
        if(port<1024 || port>65535) throw new IllegalArgumentException("GB playback requires unprivileged loopback ports");
        return port;
    }

    public GbEngine openEngine() {
        return new GbEngine("127.0.0.1",settings.sip,
                new LabPlaybackDispatcher.Configuration(settings.rtpReceiver,settings.rtpSource,provider));
    }

    @Override public void close() { provider.close(); }
}
