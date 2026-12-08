package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.onvif.PairedOnvifEngine;
import io.github.lunasaw.devicesimulator.onvif.PairedMulticastOnvifEngine;
import io.github.lunasaw.devicesimulator.onvif.PairedOnvifOptions;

/** Explicit entry point: stock Main continues to use released standalone ONVIF 0.1.2. */
public final class PairedMain {
    public static void main(String[] args) throws Exception {
        Main.launch((main, sub) -> {
            var settings = PairedOnvifOptions.from(System::getenv);
            String namespace = System.getenv("DS_ONVIF_NAMESPACE");
            int capacity = Integer.parseInt(System.getenv().getOrDefault("DS_ONVIF_PAIRED_CAP", "16"));
            return switch (System.getenv().getOrDefault("DS_ONVIF_DISCOVERY_MODE", "grouped-loopback")) {
                case "grouped-loopback" -> new PairedOnvifEngine(main, sub, namespace, capacity,
                    settings.credentials(), settings.archive());
                case "isolated-multicast" -> {
                    if (settings.archive() != null)
                        throw new IllegalArgumentException("Isolated multicast fixture does not enable archives");
                    yield new PairedMulticastOnvifEngine(main, sub, namespace, capacity, settings.credentials());
                }
                default -> throw new IllegalArgumentException("Unsupported paired ONVIF discovery mode");
            };
        });
    }
}
