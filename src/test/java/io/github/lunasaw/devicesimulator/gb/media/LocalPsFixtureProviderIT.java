package io.github.lunasaw.devicesimulator.gb.media;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LocalPsFixtureProviderIT {
    @Test void previewDecodesDuringStreamAndStatsAreLeaseScoped(@TempDir Path scratch) throws Exception {
        var loop=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,loop)) {
            int source;
            try(var spare=new DatagramSocket(0,loop)) { source=spare.getLocalPort(); }
            var dest=new InetSocketAddress(loop,peer.getLocalPort());
            var receiver=new RtpReceiverPolicy(dest.getPort(),dest.getPort(),false);
            var spec=new LabLiveDispatcher.FixtureSpec("test","34020000001310000001",dest,source,96,
                    10_000_001L,LocalPsFixtureProvider.FIXTURE_SECONDS);
            try(var provider=LocalPsFixtureProvider.prepare(receiver,source)) {
                var idle=new LocalPsFixtureProvider.StreamStats(0,0,0);
                var lease=provider.reserve(spec).join();
                assertEquals(idle,provider.stats());
                assertEquals(0,provider.previewMp4().length);
                lease.start();
                peer.setSoTimeout(2500);
                var packet=new DatagramPacket(new byte[1500],1500);
                peer.receive(packet);
                assertTrue(provider.stats().bytesSent()>=packet.getLength());
                var video=provider.previewMp4();
                assertTrue(video.length>0);
                var file=Files.write(scratch.resolve("preview.mp4"),video);
                video[0]++;
                assertNotEquals(video[0],provider.previewMp4()[0]);
                var decoder=new ProcessBuilder("ffmpeg","-nostdin","-loglevel","error","-xerror","-i",file.toString(),
                        "-map","0:v:0","-f","rawvideo","-pix_fmt","yuv420p","-threads","1",scratch.resolve("frames.yuv").toString()).start();
                try {
                    assertTrue(decoder.waitFor(5,TimeUnit.SECONDS));
                    assertEquals(0,decoder.exitValue());
                    assertEquals(160*90*3/2*10*LocalPsFixtureProvider.FIXTURE_SECONDS,Files.size(scratch.resolve("frames.yuv")));
                } finally { decoder.destroyForcibly(); }
                assertTrue(provider.stats().kbps()>0);
                lease.release();
                assertEquals(idle,provider.stats());
                assertEquals(0,provider.previewMp4().length);
                var next=provider.reserve(spec).join();
                assertEquals(idle,provider.stats());
                next.start();
                assertArrayEquals(Files.readAllBytes(file),provider.previewMp4());
                next.release();
            }
        }
    }
}
