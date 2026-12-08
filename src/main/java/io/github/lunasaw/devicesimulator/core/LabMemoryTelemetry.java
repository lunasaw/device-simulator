package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.management.ManagementFactory;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.management.ObjectName;

/** In-process opt-in diagnostic; no listener, arbitrary command, or service API. */
public final class LabMemoryTelemetry {
    private LabMemoryTelemetry() {}

    public static void install(String role) throws Exception {
        String configured = System.getenv("DS_MEMORY_PROBE_DIR");
        if (configured == null || configured.isBlank()) return;
        if (!role.matches("sim|peer-[0-9]{4,5}")) throw new IllegalArgumentException("Invalid diagnostic role");
        Path dir=Path.of(configured).toAbsolutePath().normalize();
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS) ||
           !Files.getPosixFilePermissions(dir).equals(java.util.Set.of(PosixFilePermission.OWNER_READ,
                   PosixFilePermission.OWNER_WRITE,PosixFilePermission.OWNER_EXECUTE))) {
            throw new IllegalArgumentException("Private diagnostic directory required");
        }
        var executor=Executors.newSingleThreadScheduledExecutor(r -> {
            var t=new Thread(r,"lab-memory-telemetry"); t.setDaemon(true); return t;
        });
        Path request=dir.resolve(role+".request");
        var json=new ObjectMapper();
        executor.scheduleWithFixedDelay(() -> {
            try {
                if(!Files.isRegularFile(request,LinkOption.NOFOLLOW_LINKS) || Files.size(request)>80)return;
                String nonce=Files.readString(request).strip();
                if(!nonce.matches("[a-f0-9]{32}"))return;
                Path result=dir.resolve(role+"-"+nonce+".json");
                if(Files.exists(result,LinkOption.NOFOLLOW_LINKS))return;
                Files.delete(request);
                long before=gcCount();
                ManagementFactory.getMemoryMXBean().gc();
                long after=gcCount();
                var heap=ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                Map<String,Object> sample = new LinkedHashMap<>();
                sample.put("pid",ProcessHandle.current().pid());
                sample.put("nonce",nonce);
                sample.put("gcBefore",before);
                sample.put("gcAfter",after);
                sample.put("heapLiveKiB",heap.getUsed()/1024);
                sample.put("heapCommittedKiB",heap.getCommitted()/1024);
                for(var pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
                    if(pool.getName().equals("direct")||pool.getName().equals("mapped"))
                        sample.put(pool.getName()+"KiB",pool.getMemoryUsed()/1024);
                }
                try {
                    var raw=ManagementFactory.getPlatformMBeanServer().invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"),
                        "vmNativeMemory",new Object[]{new String[]{"summary"}},new String[]{"[Ljava.lang.String;"});
                    var m=java.util.regex.Pattern.compile("Total: reserved=\\d+KB, committed=(\\d+)KB").matcher(String.valueOf(raw));
                    if(m.find()) sample.put("nativeCommittedKiB",Long.valueOf(m.group(1)));
                } catch(Exception ignored) { /* Optional NMT, explicit absence in evidence. */ }
                Path tmp=Files.createTempFile(dir,"result-",".tmp");
                try {
                    Files.write(tmp,json.writeValueAsBytes(sample));
                    Files.move(tmp,result,StandardCopyOption.ATOMIC_MOVE);
                } finally { Files.deleteIfExists(tmp); }
            } catch(Exception ignored) { /* Tester times out; never fabricate a successful measurement. */ }
        },0,500,TimeUnit.MILLISECONDS);
    }

    private static long gcCount() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
            .mapToLong(GarbageCollectorMXBean::getCollectionCount).filter(n->n>=0).sum();
    }
}
