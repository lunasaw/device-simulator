package io.github.lunasaw.devicesimulator.peer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SipLabPeerTest {
    @TempDir Path directory;

    @Test
    @Timeout(30)
    void authenticatesARealRegisterHeartbeatAndUnregisterInSeparateProcesses() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int webPort;
        try (ServerSocket reserved = new ServerSocket(0, 16, loopback)) {
            webPort = reserved.getLocalPort();
        }
        int sipPort;
        do {
            try (DatagramSocket reserved = new DatagramSocket(0, loopback)) {
                sipPort = reserved.getLocalPort();
            }
        } while (sipPort == webPort);
        Path password = Files.writeString(directory.resolve("peer-password.txt"), "loopback-fixture-password");
        Path wrong = Files.writeString(directory.resolve("wrong-password.txt"), "wrong-fixture-password");
        Path peerLog = directory.resolve("peer.log");
        Process peer = javaProcess(SipLabPeer.class.getName(), String.valueOf(sipPort), String.valueOf(webPort),
                "34020000002000000001", password.toString(), "10")
                .redirectErrorStream(true).redirectOutput(peerLog.toFile()).start();
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + webPort + "/api/evidence"))
                    .timeout(Duration.ofSeconds(1)).GET().build();
            awaitEvidence(peer, peerLog, http, request);

            Path negativeLog = directory.resolve("negative-client.log");
            Process rejected = clientProcess(sipPort, wrong, "bad", negativeLog);
            assertTrue(rejected.waitFor(7, TimeUnit.SECONDS), "wrong-password client did not finish");
            assertEquals(0, rejected.exitValue(), Files.readString(negativeLog));
            JsonNode afterReject = awaitEvidence(peer, peerLog, http, request);
            assertEquals(1, afterReject.path("challenges").asLong());
            assertEquals(1, afterReject.path("authFailures").asLong());
            assertEquals(0, afterReject.path("registeredUnique").asLong());

            Path positiveLog = directory.resolve("positive-client.log");
            Process accepted = clientProcess(sipPort, password, "good", positiveLog);
            assertTrue(accepted.waitFor(12, TimeUnit.SECONDS), "valid client did not complete");
            assertEquals(0, accepted.exitValue(), Files.readString(positiveLog));
            JsonNode evidence = awaitEvidence(peer, peerLog, http, request);
            assertEquals(3, evidence.path("challenges").asLong());
            assertEquals(1, evidence.path("authFailures").asLong());
            assertEquals(1, evidence.path("registeredUnique").asLong());
            assertEquals(1, evidence.path("heartbeatAccepted").asLong());
            assertEquals(1, evidence.path("unregisteredUnique").asLong());
            assertEquals(0, evidence.path("activeRegistrations").asLong());
            assertEquals(0, evidence.path("online").asLong());
            assertNotEquals(evidence.path("registeredIdsSha256"), evidence.path("onlineIdsSha256"));
        } finally {
            peer.destroy();
            if (!peer.waitFor(4, TimeUnit.SECONDS)) peer.destroyForcibly();
        }
    }

    private static Process clientProcess(int port, Path password, String outcome, Path log) throws IOException {
        ProcessBuilder command = javaProcess(Client.class.getName(), String.valueOf(port), outcome);
        command.environment().put("DEVICE_SIMULATOR_SIP_PASSWORD_FILE", password.toString());
        command.environment().remove("DEVICE_SIMULATOR_SIP_DEVICE_PASSWORDS_FILE");
        command.environment().remove("DEVICE_SIMULATOR_SIP_SERVER_ID");
        return command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static ProcessBuilder javaProcess(String type, String... arguments) {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        command.add(type);
        java.util.Collections.addAll(command, arguments);
        return new ProcessBuilder(command);
    }

    private static JsonNode awaitEvidence(Process peer, Path peerLog, HttpClient http, HttpRequest request)
            throws Exception {
        for (int i = 0; i < 40 && peer.isAlive(); i++) {
            try {
                var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) return new ObjectMapper().readTree(response.body());
            } catch (IOException e) {
                Thread.sleep(75);
            }
        }
        throw new AssertionError("peer evidence not available: " + Files.readString(peerLog));
    }

    public static final class Client {
        public static void main(String[] args) throws Exception {
            try (var gb = new io.github.lunasaw.devicesimulator.gb.GbEngine("127.0.0.1", Integer.parseInt(args[0]))) {
                String id = "34020000001320000001";
                boolean registered = gb.start(id).get(3, TimeUnit.SECONDS);
                if ("bad".equals(args[1])) {
                    if (registered) throw new AssertionError("wrong password registered");
                    return;
                }
                if (!registered || !gb.tick(id).get(3, TimeUnit.SECONDS) || !gb.stop(id).get(3, TimeUnit.SECONDS)) {
                    throw new AssertionError("SIP REGISTER/heartbeat/unregister did not all receive confirmation");
                }
            }
        }
    }
}
