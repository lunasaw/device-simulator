package io.github.lunasaw.devicesimulator.gb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ManagedSipBundleTest {
    @TempDir Path temp;
    @Test void readsOneServerSettingAndDoesNotExposeItInDiagnostics() throws Exception {
        var file = bundle("fixture only");
        var config = ManagedSipBundle.read(file);
        assertEquals("127.0.0.1",config.host());
        assertEquals(5090,config.port());
        assertEquals("34020000002000000002",config.serverId());
        assertEquals("34020000001320000322",config.deviceId());
        assertEquals("fixture only",config.password());
        assertFalse(config.toString().contains("fixture"));
    }
    @Test void missingOrEmptyServerPasswordDoesNotFallBackToADefault() throws Exception {
        assertThrows(IllegalArgumentException.class,()->ManagedSipBundle.read(bundle("")));
        assertThrows(IllegalArgumentException.class,()->ManagedSipBundle.read(temp.resolve("absent")));
    }
    private Path bundle(String password) throws Exception {
        var file=temp.resolve("shared.properties"); var p=new Properties();
        p.setProperty("host","127.0.0.1"); p.setProperty("port","5090");
        p.setProperty("serverId","34020000002000000002"); p.setProperty("deviceId","34020000001320000322");
        p.setProperty("revision","1"); p.setProperty("password",password);
        try(var stream=Files.newOutputStream(file)){p.store(stream,null);}
        return file;
    }
}
