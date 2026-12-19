package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.onvif.server.DeviceManagement;
import io.github.lunasaw.onvif.server.MediaProvider;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.github.lunasaw.devicesimulator.core.Inputs.obj;

/** Maps one boot's SDK calls to the same channel objects used by the management API and GB. */
final class SharedCamera implements MediaProvider, DeviceManagement {
    private final DevicePort device;
    private final String first;
    private final String mac;
    private final String defaultIp;

    SharedCamera(DevicePort device, String first, UUID uuid) {
        this.device = device;
        this.first = first;
        long n = uuid.getLeastSignificantBits();
        mac = String.format(Locale.ROOT,"02:%02X:%02X:%02X:%02X:%02X",n>>32&255,n>>24&255,n>>16&255,n>>8&255,n&255);
        defaultIp = "192.168." + (n>>8&255) + "." + ((n&255)%254+1);
    }

    @Override public Network network() {
        var n = device.snapshot().path("network");
        return new Network(mac,n.path("address").asText(defaultIp),n.path("prefix").asInt(24));
    }
    @Override public void network(Network next) {
        if (!mac.equals(next.mac())) throw new IllegalArgumentException();
        device.change(first,"network",obj().put("address",next.address()).put("prefix",next.prefix()));
    }
    @Override public void reboot() { device.reboot(); }

    @Override public List<Profile> profiles() {
        var profiles = new ArrayList<Profile>();
        var media = device.media();
        for (JsonNode channel : device.snapshot().required("channels")) {
            String source = channel.required("channelId").asText();
            String prefix = first.equals(source) ? "" : source+"_";
            for (String role : List.of("main","sub")) {
                boolean main = role.equals("main");
                profiles.add(new Profile(prefix+role,source,media.hevc(source,role)?"H265":"H264",
                    main?640:320,main?360:180,main?15:10,channel.path("video").path(role).asInt(768)));
            }
        }
        return List.copyOf(profiles);
    }

    private JsonNode channel(String id) {
        for (var item : device.snapshot().required("channels"))
            if (id.equals(item.path("channelId").asText())) return item;
        throw new IllegalArgumentException();
    }
    private String source(String token) {
        String source = token.equals("main") || token.equals("sub") ? first : token.substring(0,token.lastIndexOf('_'));
        if (!channel(source).path("online").asBoolean()) throw new IllegalStateException("Channel unavailable");
        return source;
    }
    private String role(String token) { return token.substring(token.lastIndexOf('_')+1); }

    @Override public void bitrate(String token, int kbps) {
        device.change(source(token),"video",obj().put(role(token),kbps));
    }
    @Override public Image image(String source) {
        var v=channel(source).path("video");
        return new Image(v.path("brightness").asInt(50),v.path("contrast").asInt(50),v.path("saturation").asInt(50));
    }
    @Override public void image(String source, Integer brightness, Integer contrast, Integer saturation) {
        var changes=obj();
        if (brightness!=null) changes.put("brightness",brightness);
        if (contrast!=null) changes.put("contrast",contrast);
        if (saturation!=null) changes.put("saturation",saturation);
        device.change(source,"video",changes);
    }
    @Override public URI stream(String token) { return URI.create(device.media().rtsp(source(token),role(token))); }
    @Override public byte[] jpeg(String token) { return device.media().jpeg(source(token),role(token)); }
}
