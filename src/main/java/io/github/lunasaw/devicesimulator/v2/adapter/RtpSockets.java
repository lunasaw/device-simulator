package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;

import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.concurrent.ThreadLocalRandom;

final class RtpSockets {
    private RtpSockets() {}

    static DatagramSocket bind(InetAddress address, DeploymentPolicy policy) throws SocketException {
        var range = policy.rtpRange();
        if (range == null) return new DatagramSocket(new InetSocketAddress(address, 0));
        // RTSP announces p and p+1. Reserve only a free even RTP socket, leaving room for RTCP.
        int first = range.firstEven();
        int pairs = (range.last() - first + 1) / 2;
        int start = ThreadLocalRandom.current().nextInt(pairs);
        for (int i = 0; i < pairs; i++) {
            int port = first + 2 * ((start + i) % pairs);
            try {
                return new DatagramSocket(new InetSocketAddress(address, port));
            } catch (BindException busy) {
                if (i + 1 == pairs) throw busy;
            }
        }
        throw new BindException("RTP port range exhausted");
    }
}
