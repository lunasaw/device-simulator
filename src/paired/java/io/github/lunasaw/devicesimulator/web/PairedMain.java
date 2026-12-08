package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.onvif.PairedOnvifEngine;
import io.github.lunasaw.devicesimulator.onvif.PairedOnvifOptions;

/** Explicit entry point: stock Main continues to use released standalone ONVIF 0.1.2. */
public final class PairedMain {
    public static void main(String[] args) throws Exception {
        Main.launch((main, sub) -> {
            var settings = PairedOnvifOptions.from(System::getenv);
            return new PairedOnvifEngine(main, sub, System.getenv("DS_ONVIF_NAMESPACE"),
                Integer.parseInt(System.getenv().getOrDefault("DS_ONVIF_PAIRED_CAP", "16")),
                settings.credentials(), settings.archive());
        });
    }
}
