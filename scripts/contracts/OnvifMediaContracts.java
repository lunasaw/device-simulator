package io.github.lunasaw.onvif.server;

import io.github.lunasaw.devicesimulator.media.OnvifMediaFixture;
import io.github.lunasaw.onvif.server.CameraContract.Camera;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import org.w3c.dom.Element;
import static io.github.lunasaw.onvif.server.OnvifContracts.*;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

final class OnvifMediaContracts {
    static final String MEDIA1="media_service", SECOND="media2_service", IMAGE="imaging_service";
    static final String LEGACY="<trt:GetProfiles/>";
    static final String SETUP="<trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport>"
        +"<tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup>";
    static final String SOURCE=element("timg:VideoSourceToken","C1");

    static String stream(String token,boolean second) {
        return second ? "<tr2:GetStreamUri>"+element("tr2:Protocol","RTSP")+element("tr2:ProfileToken",token)+"</tr2:GetStreamUri>"
            : "<trt:GetStreamUri>"+SETUP+element("trt:ProfileToken",token)+"</trt:GetStreamUri>";
    }

    static Map<String,Element> profiles(OnvifServer s,boolean second) throws Exception {
        var op=soap(s,second?SECOND:MEDIA1,second?"<tr2:GetProfiles><tr2:Type>All</tr2:Type></tr2:GetProfiles>":LEGACY);
        Map<String,Element> result=new LinkedHashMap<>();
        for(var profile:all(op,second?MEDIA2:MEDIA,"Profiles")) {
            String token=profile.getAttribute("token");
            check(!token.isBlank() && result.putIfAbsent(token,profile)==null,"profile tokens");
        }
        return result;
    }

    static void verify() throws Exception {
        var model=new Camera("D7");
        try(var fixture=new OnvifMediaFixture();var s=camera(model)) {
            var old=profiles(s,false);
            check(old.containsKey("main") && old.containsKey("sub") && !old.containsKey("C2_main"),"Media1 codec filter");
            for(String key:List.of("main","sub")) {
                var single=soap(s,MEDIA1,"<trt:GetProfile>"+element("trt:ProfileToken",key)+"</trt:GetProfile>");
                check(first(single,MEDIA,"Profile").getAttribute("token").equals(key)
                    && text(single,TYPES,"SourceToken").equals("C1") && text(single,TYPES,"Encoding").equals("H264"),"legacy profile");
            }
            pass("MEDIA-001","Media1 可逐一读取主辅 Profile 及 C1 来源，隐藏 H.265 主流");
            var uris=new HashMap<String,URI>();
            for(String key:List.of("main","sub")) {
                var uri=URI.create(text(soap(s,MEDIA1,stream(key,false)),TYPES,"Uri"));
                check(uri.equals(model.stream(key)) && key.equals(uri.getPath().substring(1)),"stream token route");
                uris.put(key,uri);
            }
            call(s,MEDIA1,stream("missing",false),400);
            pass("MEDIA-002","按 main、sub 分别请求 RTSP 地址并核对路径，未知 Profile 拒绝");
            var refs=new HashSet<String>();
            for(var entry:uris.entrySet()) {
                var shape=fixture.shape(entry.getValue());
                var p=old.get(entry.getKey());
                check(number(p,"Width")==shape.width() && number(p,"Height")==shape.height()
                    && number(p,"FrameRateLimit")==shape.fps() && text(p,TYPES,"Encoding").equals(shape.encoding())
                    && refs.add(shape.source()),"stream metadata mismatch");
            }
            pass("MEDIA-003","按返回地址检查两路内存帧计划的素材、编码、尺寸和每秒帧数与 Profile 一致");
            var multi=profiles(s,true);
            Set<URI> distinct=new HashSet<>();
            for(var p:model.profiles()) {
                check(multi.containsKey(p.token()) && text(multi.get(p.token()),TYPES,"SourceToken").equals(p.source()),"source binding");
                var route=URI.create(text(soap(s,SECOND,stream(p.token(),true)),MEDIA2,"Uri"));
                check(route.equals(model.stream(p.token())) && distinct.add(route),"duplicate profile route");
            }
            model.offline=true;
            call(s,SECOND,stream("main",true),500);
            soap(s,SECOND,stream("C2_main",true));
            call(s,SECOND,stream("bad",true),400);
            model.offline=false;
            check(multi.size()==4 && distinct.size()==4,"two streams per channel");
            pass("MEDIA-004","两通道各两条 Profile 和地址独立，C1 主流不可用时 C2 可读，错误令牌不回退");
            var enc=soap(s,MEDIA1,"<trt:GetVideoEncoderConfigurations/>");
            var all=all(enc,MEDIA,"Configurations");
            check(all.size()==old.size(),"legacy encoders");
            for(var cfg:all) {
                var token=cfg.getAttribute("token").substring("encoder-".length());
                var profile=old.get(token);
                var opts=soap(s,MEDIA1,"<trt:GetVideoEncoderConfigurationOptions>"+element("trt:ProfileToken",token)
                    +"</trt:GetVideoEncoderConfigurationOptions>");
                var bounds=first(opts,TYPES,"BitrateRange");
                check(number(opts,"Width")==number(profile,"Width") && number(opts,"Height")==number(cfg,"Height")
                    && number(first(opts,TYPES,"FrameRateRange"),"Max")==number(profile,"FrameRateLimit")
                    && number(bounds,"Min")==64 && number(bounds,"Max")==2048
                    && number(cfg,"BitrateLimit")==number(profile,"BitrateLimit"),"encoder options");
            }
            pass("MEDIA-005","逐个编码配置比对 Profile 和可选分辨率、帧率及码率范围");
            var set="<trt:SetVideoEncoderConfiguration><trt:Configuration token='encoder-main'>"
                +"<tt:RateControl><tt:BitrateLimit>512</tt:BitrateLimit></tt:RateControl></trt:Configuration>"
                +"<trt:ForcePersistence>true</trt:ForcePersistence></trt:SetVideoEncoderConfiguration>";
            soap(s,MEDIA1,set);
            call(s,MEDIA1,set.replace("512","2049"),400);
            model.busy=true;
            call(s,MEDIA1,set.replace("512","700"),500);
            model.busy=false;
            check(number(profiles(s,false).get("main"),"BitrateLimit")==512,"bitrate rollback");
            var filtered=soap(s,SECOND,"<tr2:GetProfiles><tr2:Token>C2_main</tr2:Token><tr2:Type>VideoEncoder</tr2:Type></tr2:GetProfiles>");
            check(all(filtered,MEDIA2,"Profiles").size()==1 && first(filtered,MEDIA2,"Profiles").getAttribute("token").equals("C2_main")
                && text(filtered,TYPES,"Encoding").equals("H265") && all(filtered,MEDIA2,"VideoSource").isEmpty(),"type filter");
            call(s,SECOND,"<tr2:GetProfiles><tr2:Type>unsupported</tr2:Type></tr2:GetProfiles>",400);
            check(profiles(s,false).keySet().equals(old.keySet()),"legacy compatibility");
            pass("MEDIA-007","Media2 联合过滤 Token 和 Type，排除无关来源，旧 Media1 列表保持可读");
            var main2=URI.create(text(soap(s,SECOND,stream("C2_main",true)),MEDIA2,"Uri"));
            check(fixture.shape(main2).encoding().equals(text(filtered,TYPES,"Encoding")),"HEVC metadata");
            call(s,SECOND,stream("C2_main",true).replace("RTSP","bad"),400);
            pass("MEDIA-008","Media2 返回的 C2 地址对应 H.265 内存源与编码配置，错误协议被拒");
            String snap="<tr2:GetSnapshotUri>"+element("tr2:ProfileToken","C2_main")+"</tr2:GetSnapshotUri>";
            URI uri=URI.create(text(soap(s,SECOND,snap),MEDIA2,"Uri"));
            Instant before=Instant.now();
            var image=call(s,uri.toString(),null,200);
            Instant captured=Instant.parse(image.response.getFirst("X-Captured-At"));
            check(!captured.isBefore(before) && !captured.isAfter(Instant.now()) && image.response.getFirst("Content-Type").equals("image/jpeg")
                && Arrays.equals(image.out.toByteArray(),model.jpeg("C2_main")),"snapshot");
            call(s,uri.toString(),null,404);
            call(s,SECOND,snap.replace("C2_main","missing"),400);
            pass("MEDIA-009","一次性快照地址提供指定来源的 Mock JPEG 字节和采集 UTC，重用与错误令牌均拒绝");
            var options=soap(s,IMAGE,"<timg:GetOptions>"+SOURCE+"</timg:GetOptions>");
            String get="<timg:GetImagingSettings>"+SOURCE+"</timg:GetImagingSettings>";
            var initial=soap(s,IMAGE,get);
            for(String field:List.of("Brightness","Contrast","ColorSaturation")) {
                var range=first(options,TYPES,field);
                check(number(range,"Min")==0 && number(range,"Max")==100 && number(initial,field)==50,"imaging "+field);
            }
            call(s,IMAGE,get.replace("C1","bad"),400);
            pass("MEDIA-010","按源核对亮度、对比度和饱和度的当前值及上下限，未知来源拒绝");
            String imageWrite="<timg:SetImagingSettings>"+SOURCE+"<timg:ImagingSettings>"
                +element("tt:Brightness","78")+"</timg:ImagingSettings></timg:SetImagingSettings>";
            soap(s,IMAGE,imageWrite);
            call(s,IMAGE,imageWrite.replace("78","101"),400);
            var changed=soap(s,IMAGE,get);
            check(number(changed,"Brightness")==78 && number(changed,"Contrast")==50 && number(changed,"ColorSaturation")==50,
                "imaging update");
            pass("MEDIA-011","亮度写后读回，越界值不生效，未指定的对比度和饱和度保持");
            fixture.readers(uris.get("main"));
            pass("MEDIA-013","直连主流的两个内存读者独立推进，释放一个不影响另一个，重复关闭幂等");
        }
        try(var rebound=camera(model)) {
            var after=profiles(rebound,false);
            check(number(after.get("main"),"BitrateLimit")==512 && number(after.get("sub"),"BitrateLimit")==768,"persisted bitrate");
            pass("MEDIA-006","主流码率写后回读，拒绝越界值和忙时更改，重新绑定后主辅配置独立保留");
        }
    }
    private static int number(Element scope,String name) { return Integer.parseInt(text(scope,TYPES,name)); }
}
