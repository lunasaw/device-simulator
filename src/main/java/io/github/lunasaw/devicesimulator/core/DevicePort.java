package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;

/** A capability issued to a single boot. The device fences all mutations. */
public interface DevicePort {
    ObjectNode snapshot();
    default ObjectNode ptz(String channelId) {
        return (ObjectNode) Inputs.find(snapshot().path("channels"), "channelId", channelId).required("ptz");
    }
    DeviceMedia media();
    void reboot();
    void change(String channelId, String operation, ObjectNode args);
}
