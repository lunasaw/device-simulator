package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.gb.media.LabPlaybackDispatcher;

/** Test-only factory; scale runs never consult deployment credentials or alternate targets. */
public final class ScaleEngineFixture {
    private ScaleEngineFixture() {}
    public static GbEngine create(int sipPort,String registrar,String password,LabPlaybackDispatcher.Configuration playback) {
        return new GbEngine("127.0.0.1",sipPort,registrar,id->password,false,playback);
    }
}
