package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import java.util.function.Consumer;

/** A committed revocation. An omitted channel revokes the whole binding, including its subscriptions. */
public record AuthorityChange(String scene, String protocol, String managed, String controller,
                              String channel, String peer, String lease) {
    public static AuthorityChange peer(String scene, String peer) {
        return new AuthorityChange(scene, null, null, null, null, peer, null);
    }

    public static AuthorityChange protocol(String scene, String protocol, String managed) {
        return new AuthorityChange(scene, protocol, managed, null, null, null, null);
    }

    public static AuthorityChange lease(String scene, String upper, String lease) {
        return new AuthorityChange(scene, "GB28181", null, upper, null, null, Objects.requireNonNull(lease));
    }

    public static AuthorityChange binding(String scene, String managed, String upper) {
        return new AuthorityChange(scene, "GB28181", managed, upper, null, null, null);
    }

    public static void compare(String scene, String managed, JsonNode previous, JsonNode current,
                               Consumer<AuthorityChange> listener) {
        if (!"REGISTERED".equals(previous.path("state").asText())) return;
        String upper = previous.path("peerId").asText();
        if (current == null || !"REGISTERED".equals(current.path("state").asText())
                || !Objects.equals(previous.get("bindingId"), current.get("bindingId"))
                || !Objects.equals(previous.get("generation"), current.get("generation"))
                || !Objects.equals(previous.get("gbId"), current.get("gbId"))
                || !Objects.equals(previous.get("leaseId"), current.get("leaseId"))) {
            listener.accept(binding(scene, managed, upper));
            return;
        }
        for (var before : previous.path("sharedChannels")) {
            boolean retained = false;
            for (var after : current.path("sharedChannels")) {
                if (before.equals(after)) {
                    retained = true;
                    break;
                }
            }
            if (!retained) listener.accept(new AuthorityChange(scene, "GB28181", managed, upper,
                    before.path("channelId").asText(), null, null));
        }
    }
}
