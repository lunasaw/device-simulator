package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Regression test for the SceneService <-> DeviceService (and PeerService) lock-order deadlock
 * triggered when scene creation/listing/workspace summary runs concurrently with device/peer reads.
 */
class SceneDeviceDeadlockRegressionTest {

    @Test
    void concurrentSceneWorkspaceListResolveAndDevicePeerOperationsNeverDeadlock(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-lock", "tok", "ptok", false, cfg)) {
            SceneService scenes = app.scenes();
            DeviceService devices = app.devices();
            OperationEngine ops = app.operations();

            String sceneId = ops.awaitTerminal(
                    scenes.createScene(ops, "req-sc-seed", "fp-sc-seed", "并发场景", "EMPTY").path("operationId").asText(),
                    3000).path("sceneId").asText();
            String devId = devices.createDeviceDirectly(sceneId,
                    StrictJson.obj().put("name", "D-init").put("templateId", "ptz").put("startNow", false), null);
            assertThat(devId).isNotBlank();

            int workers = 8;
            ExecutorService pool = Executors.newFixedThreadPool(workers);
            AtomicBoolean stop = new AtomicBoolean(false);
            AtomicInteger iterations = new AtomicInteger();
            AtomicInteger devSeq = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Throwable> failures = new CopyOnWriteArrayList<>();

            // Threads exercising SceneService -> hooks -> DeviceService/PeerService
            for (int i = 0; i < 3; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    while (!stop.get()) {
                        try {
                            scenes.listScenes(null, null, null);
                            scenes.getScene(sceneId);
                            scenes.workspace(sceneId, List.of(), List.of(), 0);
                            if (idx == 0) scenes.resolve(null, "D-", sceneId);
                            iterations.incrementAndGet();
                        } catch (Throwable t) {
                            failures.add(t);
                            stop.set(true);
                        }
                    }
                    return null;
                }));
            }

            // Threads exercising DeviceService -> SceneService
            for (int i = 0; i < 3; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    while (!stop.get()) {
                        try {
                            devices.listDevices(sceneId, null, null, null, null);
                            devices.getDevice(sceneId, devId);
                            devices.resolveDevices("D-", sceneId);
                            if (idx == 0 && devSeq.get() < 8) {
                                int n = devSeq.incrementAndGet();
                                if (n <= 8) {
                                    devices.createDeviceDirectly(sceneId,
                                            StrictJson.obj().put("name", "D-" + n).put("templateId", "ptz").put("startNow", false),
                                            null);
                                }
                            }
                            iterations.incrementAndGet();
                        } catch (Throwable t) {
                            failures.add(t);
                            stop.set(true);
                        }
                    }
                    return null;
                }));
            }

            // Threads exercising PeerService -> DeviceService / SceneService and concurrent createScene
            for (int i = 0; i < 2; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    int c = 0;
                    while (!stop.get()) {
                        try {
                            app.peers().listPeers(sceneId, null, null, null, null);
                            app.peers().relations(sceneId, null, null, null, true);
                            app.peers().resolvePeers(null, sceneId);
                            if (idx == 1 && c < 4) {
                                c++;
                                String req = "req-cs-" + c;
                                ObjectNode op = ops.awaitTerminal(
                                        scenes.createScene(ops, req, "fp-" + req, "并发新建-" + c, "EMPTY")
                                                .path("operationId").asText(),
                                        3000);
                                assertThat(op.path("state").asText()).isEqualTo("SUCCEEDED");
                            }
                            iterations.incrementAndGet();
                        } catch (Throwable t) {
                            failures.add(t);
                            stop.set(true);
                        }
                    }
                    return null;
                }));
            }

            start.countDown();
            Thread.sleep(1500);
            ThreadMXBean mx = ManagementFactory.getThreadMXBean();
            long[] deadlocked = mx.findDeadlockedThreads();
            stop.set(true);
            pool.shutdown();
            boolean finished = pool.awaitTermination(10, TimeUnit.SECONDS);
            if (!finished) pool.shutdownNow();

            assertThat(deadlocked).as("JVM must have no deadlocked threads").isNull();
            assertThat(finished).as("All concurrent workers must finish without blocking on a deadlock").isTrue();
            assertThat(failures).isEmpty();
            assertThat(iterations.get()).isGreaterThan(50);
        }
    }

    @Test
    void createSceneValidatesTemplateAndRollsBackWhenProvisionFails(@TempDir Path dir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("v2.adapters", "mock");
        try (V2Application app = new V2Application(dir, "run-tpl", "tok", "ptok", false, cfg)) {
            SceneService scenes = app.scenes();
            OperationEngine ops = app.operations();

            // Unknown template rejected before creating any scene record
            assertThatThrownBy(() -> scenes.createScene(ops, "req-bad-tpl", "fp-bad-tpl", "坏模板", "NO_SUCH_TEMPLATE"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            int beforeCount = scenes.listScenes(null, null, null).size();
            scenes.setHooks(new SceneService.SceneHooks() {
                @Override public int deviceCount(String s) { return 0; }
                @Override public int runningDeviceCount(String s) { return 0; }
                @Override public int peerCount(String s) { return 0; }
                @Override public List<String> activeSessions(String s) { return List.of(); }
                @Override public List<ObjectNode> previewStartIssues(String s) { return List.of(); }
                @Override public void startSceneObjects(String s) {}
                @Override public void stopSceneObjects(String s) {}
                @Override public void deleteSceneObjects(String s) {}
                @Override public void copySceneObjects(String src, String dst, String mode) {}
                @Override public void importSceneObjects(String dst, ObjectNode doc, String mode) {}
                @Override public java.util.Map<String, String> provisionDemoObjects(String s, String p, String v) { return java.util.Map.of(); }
                @Override public void provisionTemplateObjects(String s, String tpl) {
                    throw new IllegalStateException("boom-provision");
                }
                @Override public List<ObjectNode> resolveCandidates(String k, String n, String s) { return List.of(); }
            });

            ObjectNode failed = ops.awaitTerminal(
                    scenes.createScene(ops, "req-fail-tpl", "fp-fail-tpl", "失败回滚", "GB28181").path("operationId").asText(),
                    3000);
            assertThat(failed.path("state").asText()).isEqualTo("FAILED");
            assertThat(scenes.listScenes(null, null, null)).hasSize(beforeCount);
        }
    }
}
