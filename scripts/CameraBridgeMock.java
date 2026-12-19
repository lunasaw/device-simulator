package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.onvif.server.DeviceManagement.Network;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import static io.github.lunasaw.devicesimulator.core.Inputs.obj;

/** Boot fencing, native source metadata and atomic readback. No HTTP, RTSP or media processes. */
public final class CameraBridgeMock {
    private static int checks;
    private static void check(boolean valid) { if (!valid) throw new AssertionError(); checks++; }

    private static final class MockBoot implements DevicePort {
        final ObjectNode state;
        final DeviceMedia video;
        boolean active = true;
        MockBoot(ObjectNode state, DeviceMedia video) { this.state=state; this.video=video; }
        void current() { if (!active) throw new IllegalStateException("retired"); }
        @Override public ObjectNode snapshot() { current(); return state.deepCopy(); }
        @Override public DeviceMedia media() { current(); return video; }
        @Override public void reboot() { current(); active=false; }
        @Override public void change(String id,String operation,ObjectNode patch) {
            current();
            if (operation.equals("network")) { state.set(operation,patch.deepCopy()); return; }
            if (!operation.equals("video")) throw new AssertionError();
            for (var n : state.required("channels")) {
                if (!id.equals(n.path("channelId").asText())) continue;
                ObjectNode next = ((ObjectNode)n).deepCopy().withObject("/video");
                next.setAll(patch);
                video.settings(id,next,patch.has("main") || patch.has("sub"),()->((ObjectNode)n).set("video",next));
                return;
            }
            throw new AssertionError("unknown source");
        }
    }

    public static void main(String[] args) {
        var config=new Properties();
        config.setProperty("onvif.local.extended","true");
        config.setProperty("onvif.local.shared","true");
        config.setProperty("onvif.local.channel","C2");
        OnvifBinding.validate(config,"local");
        check(OnvifBinding.extension() instanceof ExtendedStartup);
        check(OnvifBinding.paired() instanceof PairedStartup);
        var defaults=OnvifOptions.read(new Properties(),"local");
        check(!defaults.extended && !defaults.shared && defaults.namespace==null);
        var options=OnvifOptions.read(config,"local");
        check(options.extended && options.shared && "default".equals(options.namespace));
        config.remove("onvif.local.extended");
        config.setProperty("onvif.local.namespace","lab");
        options=OnvifOptions.read(config,"local");
        check(!options.extended && options.shared && "lab".equals(options.namespace));
        var state=obj();
        var channels=state.putArray("channels");
        var uuid=ExtendedStartup.identity("lab","D7");
        check(uuid.equals(ExtendedStartup.identity("lab","D7")));
        check(!uuid.equals(ExtendedStartup.identity("lab","D8")));
        check(!uuid.equals(ExtendedStartup.identity("lab2","D7")));
        try (var media=new DeviceMedia(Path.of("target","mock-"+UUID.randomUUID()),new Properties())) {
            for (String id:List.of("C1","C2")) {
                channels.addObject().put("channelId",id).put("online",true);
                media.source(id,"main",id.equals("C1")?"hevc":"red");
                media.source(id,"sub","synthetic");
            }
            var boot=new MockBoot(state,media);
            var camera=new SharedCamera(boot,"C2",uuid);
            var list=camera.profiles();
            check(list.size()==4 && list.get(0).token().equals("C1_main") && list.get(0).encoding().equals("H265"));
            check(list.get(2).source().equals("C2") && list.get(2).token().equals("main"));
            camera.image("C1",30,null,null);
            camera.image("C1",null,45,60);
            check(camera.image("C1").brightness()==30 && camera.image("C1").contrast()==45);
            check(camera.image("C2").brightness()==50);
            camera.bitrate("C1_main",900);
            check(camera.profiles().get(0).bitrate()==900 && camera.profiles().get(2).bitrate()==768);
            try { camera.bitrate("C1_main",8192); throw new AssertionError(); }
            catch (IllegalArgumentException expected) { check(camera.profiles().get(0).bitrate()==900); }
            var nic=new Network(camera.network().mac(),"10.1.2.3",24);
            camera.network(nic);
            camera.reboot();
            var rebound=new SharedCamera(new MockBoot(state,media),"C2",uuid);
            try { camera.image("C1",80,null,null); throw new AssertionError(); }
            catch (IllegalStateException expected) { check(rebound.image("C1").brightness()==30); }
            check(rebound.network().equals(nic) && rebound.profiles().get(0).bitrate()==900);
        }
        System.out.println("CameraBridgeMock checks="+checks+" skipped=0");
    }
}
