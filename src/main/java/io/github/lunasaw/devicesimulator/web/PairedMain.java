package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.onvif.PairedOnvifEngine;

/** Explicit entry point: stock Main continues to use standalone ONVIF by default. */
public final class PairedMain {
    public static void main(String[] args) throws Exception {
        Main.launch((main, sub) -> new PairedOnvifEngine(main, sub, System.getenv("DS_ONVIF_NAMESPACE"),
            Integer.parseInt(System.getenv().getOrDefault("DS_ONVIF_PAIRED_CAP", "16"))));
    }
}
