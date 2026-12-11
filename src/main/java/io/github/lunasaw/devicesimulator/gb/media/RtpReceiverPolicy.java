package io.github.lunasaw.devicesimulator.gb.media;

/** Approved IPv4 loopback receiver ports; never infer this boundary from SDP. */
public record RtpReceiverPolicy(int first, int last, boolean compatible) {
    public RtpReceiverPolicy {
        if (first < 1024 || last > 65535 || last < first || last-first >= 64
                || (!compatible && first != last)) throw new IllegalArgumentException("Invalid RTP receiver range");
    }

    public boolean allows(int port) { return first <= port && port <= last; }

    public RtpReceiverPolicy excluding(int... ports) {
        for (int port : ports) if (allows(port)) throw new IllegalArgumentException("RTP receiver range overlaps a local or SIP port");
        return this;
    }
}
