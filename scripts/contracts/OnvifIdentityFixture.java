package io.github.lunasaw.devicesimulator.onvif;

import java.util.UUID;

/** Exercise the same namespace-to-EPR mapping as the extended binding without starting it. */
public final class OnvifIdentityFixture {
    public static UUID identity(String namespace, String serial) { return ExtendedStartup.identity(namespace,serial); }
}
