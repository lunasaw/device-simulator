package io.github.lunasaw.devicesimulator.media;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Local FFmpeg test for manual GB recordings. Ten synthetic frames must seal as one second. */
class ArchiveMuxTimeIT {
    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void oneSecondClipKeepsItsDurationAfterMuxing(boolean hevc,@TempDir Path dir) {
        String codec=hevc?"hevc":"h264";
        var raw=Video.run(List.of("ffmpeg","-nostdin","-v","error","-f","lavfi",
                "-i","testsrc2=size=96x64:rate="+Video.FPS,"-frames:v",Integer.toString(Video.FPS),
                "-c:v",hevc?"libx265":"libx264","-threads","1","-preset","ultrafast","-tune","zerolatency",
                "-f",codec,"pipe:1"),null,8);
        var sealed=Archive.mux(dir.resolve(codec+".mkv"),"archive-"+codec,hevc,out->out.write(raw),8);
        assertEquals(1000L,sealed.duration());
    }
}
