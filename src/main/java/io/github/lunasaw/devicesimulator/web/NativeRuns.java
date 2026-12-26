package io.github.lunasaw.devicesimulator.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Fixed loopback profiles. The browser never provides an executable, path, secret, or SIP address. */
final class NativeRuns implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern ZERO = Pattern.compile("STOCK_SIP t=\\d+ sessions=0 register=\\d+ challenge=\\d+ online=\\d+ offline=(\\d+) keepalive=\\d+");
    private static final Pattern SYNTHETIC_PASSWORD=Pattern.compile("[A-Za-z0-9!@#%^*._+=-]{12,128}");
    private static final int WIRE_LIMIT = 262144;
    private static final java.util.Set<String> REPORT_CSV=java.util.Set.of("heartbeat-rounds.csv","server-proc.csv",
        "server-jvm.csv","native-registry.csv","pointplay.csv","authenticated-lifecycle.csv","client-recovery.csv");
    private final Path root, fence;
    private final Config baseConfig;
    private final Path envToken;
    private volatile Config config;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private boolean closed;
    private String state = "IDLE", profile = "", runId = "", message = "", signal = "UNVERIFIED",
        pointplay = "UNVERIFIED", cleanup = "UNVERIFIED";
    private Progress progress = new Progress(0,0,0,0,0,null);
    private Path job, report, previousReport;
    private String previousReportId="";
    private long started, stopped;
    private volatile Process process;

    record Progress(int round,int totalRounds,int connections,long acks,long misses,Double p99Ms) {}
    record Verdicts(String signal,String pointplay,String cleanup,String memory,String udpCold) {}
    record Status(boolean configured,boolean active,String state,String profile,String phase,String runId,
                  Progress progress,Verdicts verdicts,boolean reportReady,String previousReportId,String message,long elapsedMs) {}
    record Target(String alias,String host,int port,String platformId,String transport,String username,
                  String usernameMode,boolean passwordConfigured) {}
    record Rules(String deviceIdTemplate,int heartbeatSeconds,int renewalSeconds,int registrationExpirySeconds,
                 int registrationWaveSize,int maxConcurrentRegistrations) {}
    record Profile(String id,String label,int port,int totalRounds,int connections,int steadySeconds,boolean standardsOnly) {}
    record TaskConfig(boolean configured,Target upstream,Rules rules,List<Profile> profiles,boolean allowCredentialOverride) {}
    private static final Profile SINGLE = new Profile("tcp-single","TCP Single",25112,3,1,15,true);
    private static final Profile PAIR = new Profile("tcp-pair","TCP Pair",25112,3,2,15,true);
    private static final Profile SMOKE = new Profile("tcp-smoke","TCP Smoke",25112,3,128,15,true);
    private static final Profile TEN_K = new Profile("tcp-10k","TCP 10,000",25060,120,10000,600,true);
    private static final Rules RULES = new Rules("3402000000132{sequence:07d}",5,150,300,128,64);

    static Profile profile(String id) {
        return switch(id) {
            case "tcp-single" -> SINGLE;
            case "tcp-pair" -> PAIR;
            case "tcp-smoke" -> SMOKE;
            case "tcp-10k" -> TEN_K;
            default -> throw new IllegalArgumentException("INVALID_PROFILE");
        };
    }

    private Target target(Profile selected) {
        return new Target("本地 SIP 基准夹具","127.0.0.1",selected.port(),"34020000002000000001",
            "TCP",null,"per-device-id",config!=null);
    }

    private List<Profile> availableProfiles() {
        return config!=null && config.releaseOnly() ? List.of(SINGLE,PAIR) : List.of(SMOKE,TEN_K,SINGLE,PAIR);
    }

    TaskConfig taskConfig() {
        var profiles=availableProfiles();
        return new TaskConfig(config!=null,target(profiles.get(0)),RULES,profiles,config!=null);
    }

    static final class TaskInput implements AutoCloseable {
        final String profile;
        final byte[] password;
        TaskInput(String profile,byte[] password) { this.profile=profile;this.password=password; }
        @Override public void close() { if(password!=null) java.util.Arrays.fill(password,(byte)0); }
    }

    TaskInput validateTask(JsonNode fields) {
        if (!fields.isObject() || !fields.path("profile").isTextual()) throw new IllegalArgumentException();
        var selected=profile(fields.path("profile").textValue());
        var keys=fields.fieldNames();
        while(keys.hasNext()) {
            switch(keys.next()) {
                case "profile" -> { }
                case "upstream" -> {
                    if (!(fields.get("upstream") instanceof com.fasterxml.jackson.databind.node.ObjectNode upstream))
                        throw new IllegalArgumentException();
                    var assertions=upstream.deepCopy();
                    assertions.remove("password");
                    matchAssertions(assertions,JSON.valueToTree(target(selected)),
                        java.util.Set.of("host","port","platformId","transport"));
                }
                case "rules" -> matchAssertions(fields.get("rules"),JSON.valueToTree(RULES),
                    java.util.Set.of("deviceIdTemplate","heartbeatSeconds","renewalSeconds","registrationExpirySeconds",
                        "registrationWaveSize","maxConcurrentRegistrations"));
                default -> throw new IllegalArgumentException();
            }
        }
        JsonNode password=fields.path("upstream").get("password");
        if(password!=null && (config==null || !password.isTextual() || !SYNTHETIC_PASSWORD.matcher(password.textValue()).matches()))
            throw new IllegalArgumentException();
        return new TaskInput(selected.id(),password==null?null:password.textValue().getBytes(StandardCharsets.US_ASCII));
    }

    private static void matchAssertions(JsonNode supplied,JsonNode expected,java.util.Set<String> allowed) {
        if (!supplied.isObject()) throw new IllegalArgumentException();
        var names=supplied.fieldNames();
        while(names.hasNext()) {
            String name=names.next();
            if(!allowed.contains(name) || !expected.get(name).equals(supplied.get(name))) throw new IllegalArgumentException();
        }
    }

    record Config(Path runner,Path jdk,String sdk,Path token,boolean releaseOnly) {
        static Config fromEnvironment(Map<String,String> env) {
            Config base=fromEnvironmentBase(env, true);
            return base==null || base.token()==null ? null : base;
        }
        static Config fromEnvironmentAllowingDeferredToken(Map<String,String> env) {
            return fromEnvironmentBase(env, false);
        }
        private static Config fromEnvironmentBase(Map<String,String> env, boolean requireToken) {
            // Linux is the measured platform. DS_NATIVE_ALLOW_NON_LINUX=1 opts in to local debugging runs elsewhere
            // (e.g. macOS); their resource samples come from ps/lsof and are not comparable with Linux /proc reports.
            boolean linux=System.getProperty("os.name").equals("Linux");
            if (!"1".equals(env.get("DS_NATIVE_ENABLED")) || (!linux && !"1".equals(env.get("DS_NATIVE_ALLOW_NON_LINUX")))) return null;
            try {
                Path runner=Path.of(env.get("DS_NATIVE_RUNNER")),jdk=Path.of(env.get("DS_NATIVE_JAVA_HOME"));
                String sdk=env.get("DS_NATIVE_SDK_CLASSPATH");
                if (!runner.isAbsolute() || !jdk.isAbsolute() || !Files.isRegularFile(runner)
                     || !runner.getFileName().toString().equals("run-native-tcp.sh")
                     || !Files.isRegularFile(runner.resolveSibling("report.py"))
                     || !Files.isExecutable(jdk.resolve("bin/java"))
                     || sdk==null || sdk.isBlank()) return null;
                Path realToken=null;
                String tokenRaw=env.get("DS_NATIVE_FIXTURE_PASSWORD_FILE");
                if (tokenRaw!=null && !tokenRaw.isBlank()) {
                    Path candidate=Path.of(tokenRaw);
                    if (candidate.isAbsolute() && Files.isRegularFile(candidate)) {
                        realToken=candidate.toRealPath();
                    } else if (requireToken) {
                        return null;
                    }
                } else if (requireToken) {
                    return null;
                }
                return new Config(runner.toRealPath(),jdk.toRealPath(),sdk,realToken,
                    "1".equals(env.get("DS_NATIVE_RELEASE_ONLY")));
            } catch (IOException | RuntimeException invalid) { return null; }
        }
    }

    NativeRuns(Path root,Path fence,Config config) {
        this.root=root.toAbsolutePath().normalize();
        this.fence=fence.toAbsolutePath().normalize();
        this.baseConfig=config;
        this.envToken=config==null ? null : config.token();
        this.config=(config!=null && config.token()!=null) ? config : null;
        if (Files.exists(fence)) { state="UNKNOWN"; message="PERSISTED_RUN_RECONCILIATION_REQUIRED"; }
    }

    /** Updates the native fixture password file path from system settings (empty falls back to env). */
    void updateFixturePasswordFile(String rawPath) {
        if (baseConfig==null) return;
        Path resolved=null;
        if (rawPath!=null && !rawPath.isBlank()) {
            try {
                Path expanded=io.github.lunasaw.devicesimulator.v2.store.V2FileStore.expandPath(rawPath);
                if (Files.isRegularFile(expanded)) {
                    resolved=expanded.toRealPath();
                }
            } catch (IOException | RuntimeException invalid) {
                resolved=null;
            }
        } else if (envToken!=null && Files.isRegularFile(envToken)) {
            resolved=envToken;
        }
        this.config=resolved==null ? null
            : new Config(baseConfig.runner(),baseConfig.jdk(),baseConfig.sdk(),resolved,baseConfig.releaseOnly());
    }

    synchronized Status snapshot() {
        var phase=switch(state) {
            case "INITIALIZING" -> "initial";
            case "RAMPING" -> "ramp";
            case "STEADY" -> "steady";
            case "DRAINING" -> "drain";
            default -> state.toLowerCase(java.util.Locale.ROOT);
        };
        return new Status(config!=null,active(),state,profile,phase,runId,progress,
            new Verdicts(signal,pointplay,cleanup,"UNVERIFIED","UNVERIFIED"),report!=null,previousReportId,message,
            started==0?0:TimeUnit.NANOSECONDS.toMillis((stopped==0?System.nanoTime():stopped)-started));
    }

    private boolean active() {
        return switch(state) {
            case "INITIALIZING","RAMPING","STEADY","DRAINING","COOLDOWN" -> true;
            default -> false;
        };
    }

    synchronized boolean blocksLegacy() { return active() || "UNKNOWN".equals(state); }

    synchronized boolean start(String selected) { return start(new TaskInput(selected,null)); }

    synchronized boolean start(TaskInput task) {
        String selected=task.profile;
        var requested=profile(selected);
        if (closed || config==null || blocksLegacy() || !availableProfiles().contains(requested)) return false;
        String id=UUID.randomUUID().toString();
        Path newJob=root.resolve("native-"+id);
        try {
            Files.createDirectory(newJob,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            try(var handle=FileChannel.open(fence,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
                var bytes=StandardCharsets.UTF_8.encode("native "+id+" "+selected+"\n");
                while(bytes.hasRemaining()) handle.write(bytes);
                handle.force(true);
            }
        } catch (IOException failure) {
            if (Files.exists(fence)) { state="UNKNOWN"; message="RUN_FENCE_UNCERTAIN"; }
            else message="LOCAL_STATE_UNAVAILABLE";
            return false;
        }
        if (report!=null) {
            previousReport=report;
            previousReportId=runId;
            report=null;
        }
        job=newJob; started=System.nanoTime(); stopped=0;
        runId=id;
        profile=selected;
        progress=new Progress(0,requested.totalRounds(),0,0,0,null);
        signal=pointplay=cleanup="PENDING";
        state="INITIALIZING";
        message="";
        byte[] password=task.password==null?null:task.password.clone();
        Config activeConfig=this.config;
        worker.execute(() -> run(activeConfig,newJob,requested,password));
        return true;
    }

    synchronized boolean stop() {
        if (!active()) return false;
        if (state.equals("COOLDOWN")) return true;
        try {
            Files.writeString(job.resolve("stop-requested"),"stop\n",StandardOpenOption.CREATE_NEW);
        } catch (java.nio.file.FileAlreadyExistsException alreadyRequested) {
            // Idempotent stop.
        } catch (IOException failure) { message="STOP_REQUEST_UNAVAILABLE"; return false; }
        state="DRAINING";
        return true;
    }

    synchronized boolean reset() {
        if (active() || state.equals("UNKNOWN") || Files.exists(fence)) return false;
        state="IDLE"; profile=runId=message=""; report=null;started=stopped=0;
        signal=pointplay=cleanup="UNVERIFIED";
        progress=new Progress(0,0,0,0,0,null);
        return true;
    }

    private Path reportFor(String id) {
        if (id==null || runId.equals(id)) return report;
        return previousReportId.equals(id) ? previousReport : null;
    }

    synchronized byte[] report(String id) throws IOException {
        Path report=reportFor(id);
        if (report==null) return null;
        String html=new String(bounded(report,2_000_000),StandardCharsets.UTF_8);
        String base="/api/native/reports/"+(id==null ? runId : id)+"/";
        for(String name:REPORT_CSV) html=html.replace("href=\""+name+"\"","href=\""+base+name+"\" download");
        return html.getBytes(StandardCharsets.UTF_8);
    }

    synchronized byte[] reportCsv(String id,String name) throws IOException {
        Path report=reportFor(id);
        return report==null || !REPORT_CSV.contains(name) ? null : bounded(report.resolveSibling(name),12_000_000);
    }

    private void run(Config activeConfig,Path work,Profile selected,byte[] password) {
        int total=selected.totalRounds();
        boolean verifiedClean=false;
        String outcome="UNKNOWN", msg="NATIVE_TEARDOWN_UNVERIFIED";
        String endingSignal="UNVERIFIED", endingPlay="UNVERIFIED";
        Path readyReport=null;
        try {
            String mode=selected.id().substring(4);
            if ("10k".equals(mode)) mode="acceptance";
            var cmd=new ProcessBuilder("/bin/bash",activeConfig.runner.toString(),mode);
            var env=cmd.environment();
            env.keySet().removeIf(k -> k.startsWith("SIP_") || k.startsWith("LOCAL_SIP_")
                || k.startsWith("STOCK_SIP_") || k.startsWith("POINTPLAY_")
                || k.equals("BASH_ENV") || k.equals("ENV") || k.equals("PYTHONPATH") || k.equals("PYTHONHOME")
                || k.equals("JAVA_TOOL_OPTIONS") || k.equals("_JAVA_OPTIONS") || k.equals("JDK_JAVA_OPTIONS"));
            env.put("JAVA_HOME",activeConfig.jdk.toString());
            env.put("SIP_SDK_CLASSPATH",activeConfig.sdk);
            if(password==null) env.put("SIP_FIXTURE_PASSWORD_FILE",activeConfig.token.toString());
            else env.put("SIP_CONSOLE_PASSWORD_STDIN","1");
            env.put("SIP_EVIDENCE_ROOT",work.toString());
            env.put("SIP_RUN_POINTER",work.resolve("evidence.pointer").toString());
            env.put("SIP_CONSOLE_STOP_FILE",work.resolve("stop-requested").toString());
            env.put("SIP_CONSOLE_COOLDOWN_SECONDS","75");
            if (total==120) env.put("LOCAL_SIP_COMBINED_APPROVED","1");
            cmd.redirectErrorStream(true).redirectOutput(work.resolve("launcher.log").toFile());
            process=cmd.start();
            try(var input=process.getOutputStream()) {
                if(password!=null) {
                    input.write(password);
                    input.write('\n');
                }
            } finally { if(password!=null) java.util.Arrays.fill(password,(byte)0); }
            while (!process.waitFor(250,TimeUnit.MILLISECONDS)) updateProgress(work,total);
            int exit=process.exitValue();
            updateProgress(work,total);
            Path evidence=evidence(work);
            if (evidence==null) return;
            JsonNode summary=find(evidence.resolve("wire.jsonl"),"summary");
            verifiedClean=clean(evidence,summary);
            if (!verifiedClean) return;
            if (exit==10 && summary.path("cancelled").asBoolean()) {
                outcome="CANCELLED";msg="CANCELLED_AUTHENTICATED_LOGOUT_VERIFIED";
                return;
            }
            var independent=readJson(evidence.resolve("verified-combined-summary.json"));
            var dialogs=readJson(evidence.resolve("pointplay-summary.json"));
            if (exit==0 && summary.path("passed_latency").asBoolean() && independent!=null
                    && independent.path("failures").isArray() && independent.path("failures").isEmpty()
                    && independent.path("rounds").asInt()==total && independent.path("total_gate_fail_rounds").asInt(-1)==0
                    && dialogs!=null && dialogs.path("failed").asInt(-1)==0
                    && dialogs.path("distinct_dialogs").asInt()==(selected==TEN_K?1200:selected==SINGLE?3:6)
                    && dialogs.path("latency_p99_under_1s").asBoolean()) {
                outcome="FAILED"; msg="SIGNAL_VERIFIED_REPORT_UNAVAILABLE";
                endingSignal=endingPlay="PASS";
                Path out=work.resolve("report");
                var create=new ProcessBuilder("/usr/bin/python3","-I",activeConfig.runner.resolveSibling("report.py").toString(),
                    "--run",evidence.toString(),"--output",out.toString(),"--label",profile);
                if (total==120) create.command().add("--acceptance");
                create.redirectErrorStream(true).redirectOutput(work.resolve("report.log").toFile());
                var generator=create.start();
                if (!generator.waitFor(50,TimeUnit.SECONDS)) { generator.destroyForcibly(); }
                else if (generator.exitValue()==0) {
                    Path index=out.resolve("index.html");
                    if (bounded(index,2_000_000).length>0) {
                        readyReport=index;
                        outcome="COMPLETE";
                        msg="SIGNAL_AND_POINTPLAY_VERIFIED_MEMORY_UNVERIFIED";
                    }
                }
            } else {
                outcome="FAILED";msg="SIGNAL_OR_POINTPLAY_VERIFICATION_FAILED";
                endingSignal="UNVERIFIED";endingPlay="UNVERIFIED";
                if (independent!=null && independent.path("total_gate_fail_rounds").asInt(0)>0) endingSignal="FAIL";
                if (dialogs!=null && dialogs.path("failed").asInt(0)>0) endingPlay="FAIL";
            }
        } catch (IOException | RuntimeException failure) {
            // Keep the failure state for the last stage reached.
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        finally {
            if(password!=null) java.util.Arrays.fill(password,(byte)0);
            synchronized(this) {
                if (verifiedClean) {
                    try { Files.delete(fence); }
                    catch(IOException retained) { outcome="UNKNOWN";msg="RUN_FENCE_RECONCILIATION_REQUIRED"; }
                }
                if (verifiedClean) progress=new Progress(progress.round,progress.totalRounds,0,progress.acks,progress.misses,progress.p99Ms);
                cleanup=verifiedClean?"PASS":"UNVERIFIED";
                stopped=System.nanoTime();
                state=outcome;
                message=msg;
                signal=endingSignal;
                pointplay=endingPlay;
                report=readyReport;
            }
        }
    }

    private synchronized void updateProgress(Path work,int total) {
        Path evidence=evidence(work);
        if (evidence==null) return;
        if (state.equals("INITIALIZING")) state="RAMPING";
        boolean cancelled=Files.isRegularFile(work.resolve("stop-requested"),LinkOption.NOFOLLOW_LINKS);
        try {
            for(String line: new String(bounded(evidence.resolve("wire.jsonl"),WIRE_LIMIT),StandardCharsets.UTF_8).split("\n")) {
                try {
                    var o=JSON.readTree(line);
                    if(o==null) continue;
                    switch(o.path("phase").asText()) {
                        case "registered" -> progress=new Progress(progress.round,total,o.path("actual").asInt(),progress.acks,progress.misses,progress.p99Ms);
                        case "schedule" -> { if (!state.equals("DRAINING")&&!state.equals("COOLDOWN")) state="STEADY"; }
                        case "progress","round" -> {
                            if((!cancelled || "progress".equals(o.path("phase").asText())) &&
                               o.path("round").asInt()>=progress.round)
                                progress=new Progress(o.path("round").asInt(),total,progress.connections,o.path("acks").asLong(),
                                    o.path("misses").asLong(),o.path("p99_ms").isNumber()?o.path("p99_ms").asDouble():null);
                        }
                        case "draining" -> state="DRAINING";
                        case "summary" -> progress=new Progress(progress.round,total,progress.connections,o.path("acks").asLong(),
                            o.path(cancelled?"sent_without_ack":"misses").asLong(),progress.p99Ms);
                        case "cooldown" -> state="COOLDOWN";
                        default -> {}
                    }
                } catch(IOException malformedPartialLine) { /* poll again after the writer flushes */ }
            }
        } catch(IOException absent) { /* runner initializes its own evidence */ }
    }

    private static Path evidence(Path work) {
        try {
            Path x=Path.of(new String(bounded(work.resolve("evidence.pointer"),4096),StandardCharsets.UTF_8).strip()).normalize();
            if (!x.isAbsolute() || !work.equals(x.getParent()) || !x.getFileName().toString().startsWith("sip-native-")
                    || !Files.isDirectory(x,LinkOption.NOFOLLOW_LINKS)) return null;
            return x;
        } catch(IOException | RuntimeException bad) { return null; }
    }

    private static boolean clean(Path e,JsonNode summary) throws IOException {
        if(summary==null || !summary.has("registered") || !summary.has("logout")) return false;
        int registered=summary.path("registered").asInt(-1), count=summary.path("logout").asInt(-2);
        String nativeState=new String(bounded(e.resolve("final.txt"),4096),StandardCharsets.UTF_8).strip();
        String resource=new String(bounded(e.resolve("final-resource.txt"),4096),StandardCharsets.UTF_8).strip();
        var offline=ZERO.matcher(nativeState);
        return registered>=0 && registered==count && offline.matches() &&
            Integer.parseInt(offline.group(1))==count && resource.startsWith("POINTAPP resource ") && resource.endsWith(" dialogs=0");
    }

    private static JsonNode find(Path file,String phase) {
        try {
            for(String line:new String(bounded(file,WIRE_LIMIT),StandardCharsets.UTF_8).split("\n")) {
                var o=JSON.readTree(line);
                if(o!=null && phase.equals(o.path("phase").asText())) return o;
            }
        } catch(IOException absent) { return null; }
        return null;
    }

    private static JsonNode readJson(Path file) {
        try { return JSON.readTree(bounded(file,65536)); }
        catch(IOException absent) { return null; }
    }

    private static byte[] bounded(Path path,int cap) throws IOException {
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Evidence unavailable");
        try(var stream=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            var bytes=stream.readNBytes(cap+1);
            if (bytes.length>cap) throw new IOException("Evidence overflow");
            return bytes;
        }
    }

    @Override public void close() {
        synchronized(this) { if(closed)return; closed=true;stop();worker.shutdown(); }
        try {
            if (!worker.awaitTermination(118,TimeUnit.SECONDS)) worker.shutdownNow();
        } catch(InterruptedException interrupted) { worker.shutdownNow();Thread.currentThread().interrupt(); }
        // Do not kill arbitrary child processes or remove a fence during uncertain teardown.
    }
}
