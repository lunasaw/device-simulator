package io.github.lunasaw.onvif.server;

import io.github.lunasaw.devicesimulator.media.OnvifMediaFixture;
import io.github.lunasaw.onvif.server.CameraContract.Camera;
import io.github.lunasaw.onvif.server.RecordingProvider.Recording;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import org.w3c.dom.Element;

import static io.github.lunasaw.onvif.server.OnvifContracts.*;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

final class OnvifReplayContracts {
    static final Instant BASE = Instant.ofEpochMilli(OnvifMediaFixture.BASE);
    private static final String SETUP = "<trp:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>"
        + "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trp:StreamSetup>";

    /** The catalog is native. Mock only the writer and the endpoint to avoid opening media or RTSP. */
    static final class Catalog implements RecordingProvider {
        final OnvifMediaFixture device;
        final String job;
        final Recording pending;
        boolean active,sealed,failed;

        Catalog(OnvifMediaFixture device) {
            this.device=device;
            var first=device.archive.jobs().get(0);
            job=first.token();
            pending=new Recording(first.recordingToken(),"manual-track","urn:device-simulator:D7:C1","C1",
                "Manual recording",BASE.plusSeconds(360),BASE.plusSeconds(364));
        }
        public List<Recording> recordings() {
            var rows=new ArrayList<>(device.archive.recordings());
            if(sealed) rows.add(pending);
            return rows;
        }
        public URI replay(Recording recording) {
            check(recordings().contains(recording),"unsealed replay requested");
            return URI.create("rtsp://127.0.0.1:5000/archive/"+recording.trackToken());
        }
        public List<Job> jobs() {
            return List.of(new Job(job,pending.token(),active,failed?State.Error:active?State.Active:State.Idle));
        }
        public void setMode(Job expected,boolean next) {
            if(failed) throw new IllegalStateException("writer unavailable");
            check(expected.equals(jobs().get(0)),"wrong job");
            if(active && !next) sealed=true;
            active=next;
        }
    }

    private static Element ask(OnvifReplay api,String op,String data,int status) throws Exception {
        var cmd=operation(parse(xml(envelope("<"+op+">"+data+"</"+op+">"))));
        String path=switch(cmd.getNamespaceURI()) {
            case REPLAY -> OnvifReplay.REPLAY_PATH;
            case RECORDING -> OnvifReplay.RECORDING_PATH;
            case SEARCH -> OnvifRecordingSearch.PATH;
            default -> throw new AssertionError("bad namespace");
        };
        var result=api.dispatch(path,cmd);
        check(result.status()==status,op+" expected "+status+" got "+result.status());
        var response=operation(parse(xml(envelope(result.body()))));
        check(status==200 ? tag(response,cmd.getNamespaceURI(),cmd.getLocalName()+"Response") : tag(response,S,"Fault"),
            "response XML "+op);
        return response;
    }

    private static String search(OnvifReplay api,String scope,String lease) throws Exception {
        var reply=ask(api,"tse:FindRecordings","<tse:Scope>"+scope+"</tse:Scope>"+element("tse:KeepAliveTime",lease),200);
        return element("tse:SearchToken",text(reply,SEARCH,"SearchToken"));
    }

    private static List<Element> page(OnvifReplay api,String key,int limit,String state) throws Exception {
        var reply=ask(api,"tse:GetRecordingSearchResults",key+element("tse:MaxResults",Integer.toString(limit)),200);
        var rows=all(reply,TYPES,"RecordingInformation");
        check(text(reply,TYPES,"SearchState").equals(state) && rows.size()<=limit,"page limits");
        return rows;
    }

    private static List<String> matches(List<Element> rows,int start,int end) {
        return rows.stream().filter(row->Instant.parse(text(row,TYPES,"EarliestRecording")).isBefore(BASE.plusSeconds(end)) &&
            BASE.plusSeconds(start).isBefore(Instant.parse(text(row,TYPES,"LatestRecording"))))
            .map(row->text(row,TYPES,"RecordingToken")).toList();
    }

    private static void directory() throws Exception {
        var rtsp=URI.create("rtsp://127.0.0.1:5000/recorded");
        try(var plain=camera(new Camera("plain"));
            var fixed=mount(new Camera("fixed"),Auth.OPEN,ORIGIN,false,3750,rtsp,null,null);
            var indexed=mount(new Camera("indexed"),Auth.OPEN,ORIGIN,false,3750,rtsp,BASE,BASE.plusSeconds(240))) {
            var off=services(plain);
            var active=services(fixed);
            var withTime=services(indexed);
            check(Collections.disjoint(off.keySet(),Set.of(RECORDING,REPLAY,SEARCH)) &&
                active.keySet().containsAll(Set.of(RECORDING,REPLAY)) && !active.containsKey(SEARCH)
                && withTime.keySet().containsAll(Set.of(RECORDING,REPLAY,SEARCH)),"recording service gating");
            for(var pair:Map.of(RECORDING,"trc",REPLAY,"trp",SEARCH,"tse").entrySet()) {
                var caps=soap(indexed,withTime.get(pair.getKey()),"<"+pair.getValue()+":GetServiceCapabilities/>");
                first(caps,pair.getKey(),"Capabilities");
            }
            call(plain,"recording_service","<trc:GetRecordings/>",404);
            call(fixed,"search_service","<tse:GetServiceCapabilities/>",404);
            pass("REPLAY-001","未启用、固定回放、带时段回放三种目录逐级增开服务，逐一读取能力");
        }
    }

    private static void searches(OnvifReplay api,Recording first,Recording second) throws Exception {
        ask(api,"tse:FindRecordings","<tse:Scope/><tse:KeepAliveTime>PT0S</tse:KeepAliveTime>",400);
        ask(api,"tse:FindRecordings","<tse:Scope><tt:Unsupported/></tse:Scope><tse:KeepAliveTime>PT10S</tse:KeepAliveTime>",400);
        String scope="<tt:IncludedSources>"+element("tt:Token",first.sourceId())+"</tt:IncludedSources>";
        var a=search(api,scope,"PT60S");
        var b=search(api,element("tt:IncludedRecordings",second.token()),"PT60S");
        check(!a.equals(b),"duplicate search cursor");
        List<String> full=new ArrayList<>();
        for(int i=0;i<30;i++) full.add(search(api,"","PT60S"));
        ask(api,"tse:FindRecordings","<tse:Scope/><tse:KeepAliveTime>PT60S</tse:KeepAliveTime>",500);
        for(String token:full) ask(api,"tse:EndSearch",token,200);
        pass("REPLAY-004","有效范围返回独立搜索令牌，非法范围或租期不占用 32 个搜索名额");
        var rows=new ArrayList<>(page(api,a,1,"Searching"));
        rows.addAll(page(api,a,1,"Completed"));
        check(matches(rows,0,300).equals(List.of(first.token(),second.token())) && matches(rows,240,255).isEmpty() &&
            matches(rows,239,256).size()==2 && matches(rows,255,256).equals(List.of(second.token())) &&
            page(api,a,1,"Completed").isEmpty(),"half-open ranges or duplicates");
        check(matches(page(api,b,2,"Completed"),0,300).equals(List.of(second.token())),"recording scope");
        pass("REPLAY-005","按源分页后以半开 UTC 区间比对空洞、相邻边界和跨段结果，完成页无重复");
        check(text(ask(api,"tse:GetSearchState",a,200),SEARCH,"State").equals("Completed"),"completed state");
        String early=search(api,"","PT30S");
        page(api,early,1,"Searching");
        for(String token:List.of(a,early)) {
            ask(api,"tse:EndSearch",token,200);
            ask(api,"tse:GetSearchState",token,400);
        }
        String expired=search(api,"","PT0.000000001S");
        ask(api,"tse:GetSearchState",expired,400);
        ask(api,"tse:GetSearchState",b,200);
        ask(api,"tse:EndSearch",b,200);
        pass("REPLAY-006","搜索完成与中断均可回收，已结束和过期令牌失效，其他查询继续可读");
    }

    private static void jobs(OnvifReplay api,Catalog catalog) throws Exception {
        var jobs=ask(api,"trc:GetRecordingJobs","",200);
        var token=text(jobs,TYPES,"JobToken");
        String job=element("trc:JobToken",token);
        String record=catalog.pending.token();
        check(!token.equals(record) && token.equals(catalog.job) && text(jobs,TYPES,"RecordingToken").equals(record) &&
            text(ask(api,"trc:GetRecordingJobConfiguration",job,200),TYPES,"RecordingToken").equals(record),"job/recording mapping");
        ask(api,"trc:GetRecordingJobConfiguration",element("trc:JobToken",record),400);
        pass("REPLAY-010","录像任务与记录令牌分离，列表及配置关联一致，混用令牌被拒");
        String activate=job+element("trc:Mode","Active");
        String entry=element("tse:RecordingToken",record);
        try(var readOnly=new OnvifReplay(catalog,ORIGIN+"/onvif/device_service",false)) {
            ask(readOnly,"trc:SetRecordingJobMode",activate,400);
        }
        catalog.failed=true;
        ask(api,"trc:SetRecordingJobMode",activate,500);
        check(text(ask(api,"trc:GetRecordingJobState",job,200),TYPES,"State").equals("Error"),"failed writer status");
        ask(api,"tse:GetRecordingInformation",entry,400);
        catalog.failed=false;
        ask(api,"trc:SetRecordingJobMode",activate,200);
        check(text(ask(api,"trc:GetRecordingJobState",job,200),TYPES,"State").equals("Active"),"active writer");
        ask(api,"tse:GetRecordingInformation",entry,400);
        ask(api,"trc:SetRecordingJobMode",job+element("trc:Mode","Idle"),200);
        check(text(ask(api,"trc:GetRecordingJobState",job,200),TYPES,"State").equals("Idle") &&
            text(ask(api,"tse:GetRecordingInformation",entry,200),TYPES,"RecordingToken").equals(record),"sealed recording");
        pass("REPLAY-011","只读模式拒绝启录，Mock 写入器故障和录制中均隐藏暂存项，转 Idle 封存后可查");
    }

    static void verify() throws Exception {
        directory();
        try(var fixture=new OnvifMediaFixture()) {
            var catalog=new Catalog(fixture);
            var rows=catalog.recordings();
            var first=rows.stream().filter(r->r.start().equals(BASE)).findFirst().orElseThrow();
            var second=rows.stream().filter(r->r.start().equals(BASE.plusSeconds(255))).findFirst().orElseThrow();
            try(var api=new OnvifReplay(catalog,ORIGIN+"/onvif/device_service",true)) {
                var items=all(ask(api,"trc:GetRecordings","",200),RECORDING,"RecordingItem");
                check(items.size()==3 && rows.size()==items.size(),"catalog size");
                for(var item:items) {
                    String key=text(item,TYPES,"RecordingToken");
                    var row=rows.stream().filter(r->r.token().equals(key)).findFirst().orElseThrow();
                    var cfg=ask(api,"trc:GetRecordingConfiguration",element("trc:RecordingToken",key),200);
                    check(text(cfg,TYPES,"SourceId").equals(row.sourceId()) && text(item,TYPES,"SourceId").equals(row.sourceId()) &&
                        text(item,TYPES,"TrackToken").equals(row.trackToken()),"catalog source");
                }
                ask(api,"trc:GetRecordingConfiguration",element("trc:RecordingToken","unknown"),400);
                pass("REPLAY-002","三条设备归档逐项回查来源和轨道，未知记录被拒");
                var info=ask(api,"tse:GetRecordingInformation",element("tse:RecordingToken",first.token()),200);
                check(text(info,TYPES,"TrackToken").equals(first.trackToken()) && Instant.parse(text(info,TYPES,"EarliestRecording")).equals(BASE) &&
                    Instant.parse(text(info,TYPES,"LatestRecording")).equals(BASE.plusSeconds(240)) &&
                    text(info,TYPES,"DataTo").equals(text(info,TYPES,"LatestRecording")),"adjacent coverage");
                ask(api,"tse:GetRecordingInformation",element("tse:RecordingToken",catalog.pending.token()),400);
                pass("REPLAY-003","相邻片段合并后的最早、最晚 UTC 与视频轨道一致，未封存记录不可见");
                searches(api,first,second);
                String replay=SETUP+element("trp:RecordingToken",first.token());
                URI route=URI.create(text(ask(api,"trp:GetReplayUri",replay,200),REPLAY,"Uri"));
                check(route.equals(catalog.replay(first)) && !route.equals(catalog.replay(second)),"recording route");
                ask(api,"trp:GetReplayUri",replay.replace("RTSP","UDP"),400);
                ask(api,"trp:GetReplayUri",SETUP+element("trp:RecordingToken",catalog.pending.token()),400);
                pass("REPLAY-007","指定令牌解析到对应封存轨道地址，未完成录像和错误协议均不回退直播");
                fixture.eof(route,first);
                pass("REPLAY-008","沿归档地址检查 2400 个内存帧索引的 UTC 与红蓝素材切换，EOF 只回调一次并释放引用");
                fixture.seek(first);
                pass("REPLAY-009","clock 范围及倍速回执正确，Immediate 重定位后从新 UTC 取帧，空洞被拒");
                jobs(api,catalog);
                fixture.crossProtocol(first);
                pass("REPLAY-012","国标与 ONVIF 游标在相同 UTC 定位同帧，空洞一致，关闭一个读者保留另一路引用");
            }
        }
    }
}
