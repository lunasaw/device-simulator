package io.github.lunasaw.devicesimulator.v2.lab;

import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.junit.jupiter.api.Assertions.*;

class LabRegistrationConcurrencyTest {
    // Use a separate Surefire fork. Only the two original daemon workers can be deadlocked.
    @Test void openLabAndUnregisterMustFinishWithoutMonitorCycle(@TempDir Path dir) throws Exception {
        var entered = new CountDownLatch(1);
        var reply = new CountDownLatch(1);
        var mock = DeviceProtocolGateway.defaultLocalGateway();
        var gate = (DeviceProtocolGateway) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DeviceProtocolGateway.class}, (proxy, method, args) -> {
                    if (method.getName().equals("unregisterBindingDetailed")) {
                        entered.countDown();
                        if (!reply.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("stub timeout");
                    }
                    return method.invoke(mock, args);
                });
        var app = new V2Application(dir, "run", "test", "page", false, new Properties(), gate, null, null, null, Clock.systemUTC());
        var mx = ManagementFactory.getThreadMXBean();
        var ops = app.operations();
        var labs = app.labs();
        try {
            String upper = app.peers().createPeerDirectly("S1",
                    obj().put("name", "upper").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            var device = obj().put("templateId", "ptz").put("startNow", true);
            device.putObject("overrides").putArray("uppers").addObject().put("peerId", upper);
            String dev = app.devices().createDeviceDirectly("S1", device, null);
            String binding = app.devices().getDevice("S1", dev).at("/status/bindings/0/bindingId").asText();
            var pair = LabPairPolicy.pair("GB28181", LabPairPolicy.target("S1", "DEVICE", dev),
                    LabPairPolicy.target("S1", "PEER", upper), "C1");
            String lab = labs.openLabDirectly("S1", "view1", pair);
            String first, second;
            // Only gate scheduling. Neither the test thread nor the stub holds a monitor during detection.
            synchronized (labs) {
                first = labs.openLab(ops, "open", "open", "S1", obj().put("viewId", "view2").set("pair", pair))
                        .path("operationId").asText();
                second = app.devices().registration(ops, "off", "off", "S1", dev, binding,
                        obj().put("action", "UNREGISTER").put("labId", lab)).path("operationId").asText();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
            }
            until(() -> Arrays.stream(mx.dumpAllThreads(false, false))
                    .anyMatch(t -> t.getThreadName().equals("ds2-op-worker") && t.getThreadState() == Thread.State.BLOCKED
                            && t.getLockInfo().getIdentityHashCode() == System.identityHashCode(app.devices())));
            reply.countDown();
            until(() -> mx.findMonitorDeadlockedThreads() != null
                    || ops.getOperation(second).has("finishedAt"));
            long[] cycle = mx.findMonitorDeadlockedThreads();
            if (cycle != null) {
                ThreadInfo[] info = mx.getThreadInfo(cycle, true, true);
                fail("openLab x registration deadlock after both gates released\n" + Arrays.toString(info));
            }
            for (String id : new String[]{first, second}) {
                assertEquals("SUCCEEDED", ops.awaitTerminal(id, 3000).path("state").asText());
            }
        } finally {
            reply.countDown();
            if (mx.findMonitorDeadlockedThreads() == null) app.close();
            else ops.close();
        }
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
    }
}
