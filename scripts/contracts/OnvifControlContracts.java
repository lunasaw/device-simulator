package io.github.lunasaw.onvif.server;

import io.github.lunasaw.devicesimulator.core.OnvifHeadFixture;
import io.github.lunasaw.onvif.client.EventClient;
import io.github.lunasaw.onvif.client.EventClient.DetailedNotification;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.w3c.dom.Element;
import static io.github.lunasaw.onvif.server.OnvifContracts.*;
import static io.github.lunasaw.onvif.server.OnvifWire.*;

final class OnvifControlContracts {
    static Element request(String name,String data) throws Exception {
        return operation(parse(xml(envelope("<"+name+">"+data+"</"+name+">"))));
    }
    static Element answer(Reply result,Element cmd,int status) throws Exception {
        check(result.status()==status,cmd.getLocalName()+" expected "+status+" got "+result.status());
        var response=operation(parse(xml(envelope(result.body()))));
        check(status==200?tag(response,cmd.getNamespaceURI(),cmd.getLocalName()+"Response"):tag(response,S,"Fault"),
            "unexpected response for "+cmd.getLocalName());
        return response;
    }
    private final OnvifHeadFixture model=new OnvifHeadFixture("D7");
    private final OnvifPtz port=new OnvifPtz(model.controls);
    private Element ptz(String action,String profile,String data,int code) throws Exception {
        var cmd=request("tptz:"+action,(profile==null?"":element("tptz:ProfileToken",profile))+data);
        return answer(port.dispatch(cmd),cmd,code);
    }
    private Element ptz(String op,String data) throws Exception { return ptz(op,"main",data,200); }
    private static String vector(String name,double x,double y,double z) {
        return "<tptz:"+name+"><tt:PanTilt x='"+x+"' y='"+y+"'/><tt:Zoom x='"+z+"'/></tptz:"+name+">";
    }
    private record Position(double pan,double tilt,double zoom) {
        void near(double x,double y,double z) {
            check(Math.abs(x-pan)<1e-7 && Math.abs(y-tilt)<1e-7 && Math.abs(z-zoom)<1e-7,"pose mismatch");
        }
    }
    private Position status(String profile,boolean panTilt,boolean zoom) throws Exception {
        var reply=ptz("GetStatus",profile,"",200);
        var moving=first(reply,TYPES,"MoveStatus");
        check(text(moving,TYPES,"PanTilt").equals(panTilt?"MOVING":"IDLE") &&
            text(moving,TYPES,"Zoom").equals(zoom?"MOVING":"IDLE"),"motion status");
        Instant.parse(text(reply,TYPES,"UtcTime"));
        var p=first(reply,TYPES,"Position");
        var a=first(p,TYPES,"PanTilt");
        return new Position(Double.parseDouble(a.getAttribute("x")),Double.parseDouble(a.getAttribute("y")),
            Double.parseDouble(first(p,TYPES,"Zoom").getAttribute("x")));
    }
    private Position idle() throws Exception { return status("main",false,false); }

    private void poses() throws Exception {
        ptz("AbsoluteMove",vector("Position",.2,.1,.3));
        status("sub",false,false).near(.2,.1,.3);
        status("C2_main",false,false).near(0,0,0);
        ptz("GetStatus","unknown","",400);
        pass("PTZ-001","main 操作后从 sub 读回同一静止姿态，另一通道不变，未知 Profile 被拒");
        ptz("AbsoluteMove",vector("Position",.3,-.1,.2));
        ptz("AbsoluteMove","main",vector("Position",2,.1,.3),400);
        idle().near(.3,-.1,.2);
        pass("PTZ-002","三轴绝对位移落在目标值，非法坐标被拒且不改变姿态");
        ptz("RelativeMove","sub",vector("Translation",.1,.3,.2),200);
        idle().near(.4,.2,.4);
        pass("PTZ-003","sub 相对移动后 main 回读三轴累加值");
        ptz("ContinuousMove",vector("Velocity",.25,0,.1)+element("tptz:Timeout","PT2S"));
        model.advance(400);
        status("sub",true,true).near(.5,.2,.44);
        pass("PTZ-004","两秒连续移动在模拟时钟推进后显示 MOVING 和对应轴位移");
        ptz("Stop",element("tptz:PanTilt","true")+element("tptz:Zoom","true"));
        var hold=idle();
        model.advance(120);
        check(hold.equals(idle()),"drift after Stop");
        pass("PTZ-005","双轴 Stop 后立即静止，推进 120 毫秒读回无漂移");
        var key=text(ptz("SetPreset",element("tptz:PresetName","entry")),PTZ,"PresetToken");
        var token=element("tptz:PresetToken",key);
        var list=ptz("GetPresets","sub","",200);
        check(first(list,PTZ,"Preset").getAttribute("token").equals(key),"new preset visibility");
        pass("PTZ-006","静止时新建预置点，另一 Profile 通过返回的令牌查到该点");
        String name="入口 & <A>";
        check(text(ptz("SetPreset",element("tptz:PresetName",name)+token),PTZ,"PresetToken").equals(key),"updated preset token");
        var row=first(ptz("GetPresets","sub","",200),PTZ,"Preset");
        check(row.getAttribute("token").equals(key) && text(row,TYPES,"Name").equals(name),"escaped preset name");
        pass("PTZ-007","特殊字符名称按原文回读，更新预置点时令牌保持不变");
        ptz("AbsoluteMove",vector("Position",0,0,0));
        check(!idle().equals(hold),"did not leave preset");
        ptz("GotoPreset",token);
        check(idle().equals(hold),"failed to restore");
        ptz("RemovePreset",token);
        ptz("GotoPreset","main",token,400);
        pass("PTZ-008","离开后可恢复预置点三轴位置，删除后原令牌不能跳转");
        check(all(ptz("GetPresets",""),PTZ,"Preset").isEmpty() && idle().equals(hold),"deleted preset changed position");
        var replacement=text(ptz("SetPreset",""),PTZ,"PresetToken");
        check(!replacement.equals(key),"stale preset token reused");
        ptz("RemovePreset",element("tptz:PresetToken",replacement));
        pass("PTZ-009","删除后列表为空，错误调用不改变位置，复用编号时旧令牌失效");
        var nodes=all(ptz("GetNodes",null,"",200),PTZ,"PTZNode");
        var configs=all(ptz("GetConfigurations",null,"",200),PTZ,"PTZConfiguration");
        check(nodes.size()==2 && configs.size()==2,"per-channel configuration");
        for(var cfg:configs) {
            String id=text(cfg,TYPES,"NodeToken");
            check(nodes.stream().anyMatch(n->n.getAttribute("token").equals(id)),"missing node");
            var opts=ptz("GetConfigurationOptions",null,element("tptz:ConfigurationToken",cfg.getAttribute("token")),200);
            var timeout=first(opts,TYPES,"PTZTimeout");
            var range=first(first(opts,TYPES,"AbsolutePanTiltPositionSpace"),TYPES,"XRange");
            check(text(timeout,TYPES,"Min").equals("PT0.001S") && text(timeout,TYPES,"Max").equals("PT30S") &&
                text(range,TYPES,"Min").equals("-1") && text(range,TYPES,"Max").equals("1"),"coordinate range");
        }
        ptz("GetNode",null,element("tptz:NodeToken","missing"),400);
        pass("PTZ-010","两组 PTZ 配置均关联有效节点，核对超时及坐标范围并拒绝错误令牌");
        ptz("ContinuousMove","<tptz:Velocity><tt:Zoom x='0.1'/></tptz:Velocity>"+element("tptz:Timeout","PT3S"));
        ptz("ContinuousMove","<tptz:Velocity><tt:PanTilt x='0.4' y='0'/></tptz:Velocity>"+element("tptz:Timeout","PT0.5S"));
        ptz("SetPreset","main","",409);
        check(all(ptz("GetPresets",""),PTZ,"Preset").isEmpty(),"moving preset committed");
        model.advance(1000);
        status("main",false,true).near(.7,.2,.54);
        ptz("ContinuousMove","<tptz:Velocity><tt:Zoom x='0'/></tptz:Velocity>");
        idle();
        pass("PTZ-011","省略轴继续移动，单轴超时独立停止，显式零停止，运动中保存预置点被拒");
        ptz("AbsoluteMove",vector("Position",0,0,0));
        model.gbMove();
        model.advance(1000);
        status("main",true,true).near(.25,-.15,.1);
        ptz("Stop","");
        model.gbPreset(7);
        var gbKey=first(ptz("GetPresets",""),PTZ,"Preset").getAttribute("token");
        model.reboot();
        idle().near(0,0,0);
        ptz("GotoPreset",element("tptz:PresetToken",gbKey));
        idle().near(.25,-.15,.1);
        check(model.ptz("C1").path("presets").get(0).path("presetId").asInt()==7,"numeric preset mapping");
        pass("PTZ-012","模拟国标解码后的移动命令由 SOAP 读回并停止，重建机头后保留数字预置点和令牌映射");
    }

    private static final String CREATE="tev:CreatePullPointSubscription";
    private static final String PATH=OnvifEvents.PATH;
    private static final String MOTION="RuleEngine/CellMotionDetector/Motion";
    private static final String SELECT="<tev:Filter>"+element("wsnt:TopicExpression","tns1:"+MOTION)
        +"<wsnt:MessageContent Dialect='"+EventFilter.ITEM+"'>boolean(//tt:SimpleItem"
        +"[@Name='VideoSourceConfigurationToken' and @Value='C1'])</wsnt:MessageContent></tev:Filter>";
    private static Element event(OnvifEvents api,String path,String op,String args,int code) throws Exception {
        var cmd=request(op,args);
        return answer(api.dispatch(path,cmd),cmd,code);
    }
    private static String subscribe(OnvifEvents port,String fields) throws Exception {
        var response=event(port,PATH,CREATE,fields,200);
        URI uri=URI.create(text(response,WSA10,"Address"));
        check(uri.getAuthority().equals(ORIGIN.getAuthority()) && OnvifEvents.acceptsPath(uri.getPath()),"subscription origin");
        return uri.getPath();
    }
    private static List<DetailedNotification> pull(OnvifEvents port,String path,String timeout,int code) throws Exception {
        var response=event(port,path,"tev:PullMessages",element("tev:Timeout",timeout)+element("tev:MessageLimit","17"),code);
        return code==200 ? EventClient.decodePullMessages(response,17).notifications() : List.of();
    }
    private static List<DetailedNotification> pull(OnvifEvents port,String path) throws Exception {
        return pull(port,path,"PT0S",200);
    }
    private static DetailedNotification one(OnvifEvents port,String path,boolean active,String operation) throws Exception {
        var rows=pull(port,path);
        check(rows.size()==1,"notification count");
        var row=rows.get(0);
        check(row.propertyOperation().equals(operation) && row.topic().equals("tns1:"+MOTION) &&
            row.source().get("VideoSourceConfigurationToken").equals("C1") &&
            row.data().get("IsMotion").equals(Boolean.toString(active)),"property filter/value");
        return row;
    }

    private static void lifecycle() throws Exception {
        try(var api=new OnvifEvents(ORIGIN.toString())) {
            var reply=event(api,PATH,CREATE,element("tev:InitialTerminationTime","PT20S"),200);
            URI uri=URI.create(text(reply,WSA10,"Address"));
            var expiry=Instant.parse(text(reply,WSN,"TerminationTime"));
            check(expiry.equals(Instant.parse(text(reply,WSN,"CurrentTime")).plusSeconds(20))
                && uri.getAuthority().equals(ORIGIN.getAuthority()) && OnvifEvents.acceptsPath(uri.getPath()),"initial lease");
            var rows=pull(api,uri.getPath());
            check(api.subscriptionCount()==1,"subscription absent");
            pass("EVENT-001","创建订阅返回有效 PullPoint 地址和 20 秒租期，能通过该地址拉取");
            check(rows.size()==2 && rows.get(0).data().get("IsMotion").equals("true")
                && rows.get(1).data().get("IsMotion").equals("false") && pull(api,uri.getPath()).isEmpty(),"legacy event pair");
            pass("EVENT-002","兼容模式按序拉到运动开始和结束，消费后空拉不重复");
            var renewal=event(api,uri.getPath(),"wsnt:Renew",element("wsnt:TerminationTime","PT60S"),200);
            check(Instant.parse(text(renewal,WSN,"TerminationTime")).isAfter(expiry) && pull(api,uri.getPath()).isEmpty(),"renewal");
            pass("EVENT-003","同一订阅续期后终止时间推进，原地址仍可用");
            event(api,uri.getPath(),"wsnt:Unsubscribe","",200);
            pull(api,uri.getPath(),"PT0S",404);
            check(api.subscriptionCount()==0,"subscription not released");
            pass("EVENT-004","退订释放订阅并使旧地址返回 Fault");
            String shortLease=subscribe(api,element("tev:InitialTerminationTime","PT0.4S"));
            pull(api,shortLease);
            long start=System.nanoTime();
            pull(api,shortLease,"PT4S",404);
            check(System.nanoTime()-start<3_000_000_000L && api.subscriptionCount()==0,"lease expiry did not interrupt wait");
            var next=subscribe(api,"");
            check(!shortLease.equals(next) && pull(api,next).size()==2,"replacement lease");
            pass("EVENT-005","订阅自然到期中断长等待，旧地址失效，新建订阅可独立拉取");
        }
    }

    private void properties() throws Exception {
        var other=new OnvifHeadFixture("D8");
        try(var api=new OnvifEvents(ORIGIN.toString(),model.controls);
            var peer=new OnvifEvents(ORIGIN.toString(),other.controls)) {
            var props=event(api,PATH,"tev:GetEventProperties","",200);
            for(String name:List.of("Motion","Tamper","SignalLoss","StorageFailure"))
                check(props.getElementsByTagName(name).getLength()==1,"missing topic "+name);
            event(api,PATH,CREATE,SELECT.replace(MOTION,"Unknown"),400);
            event(api,PATH,CREATE,SELECT.replace("C1","missing"),400);
            check(api.subscriptionCount()==0,"invalid filter registered");
            var a=subscribe(api,SELECT);
            var b=subscribe(peer,SELECT);
            one(api,a,false,"Initialized");
            one(peer,b,false,"Initialized");
            String union=subscribe(api,SELECT.replace(MOTION,"VideoSource/Tamper|tns1:VideoSource/SignalLoss|tns1:Device/Hardware/StorageFailure"));
            check(pull(api,union).size()==3,"union of topics");
            model.alarm("C2","motion",true);
            model.alarm("C1","tamper",true);
            var tamper=pull(api,union);
            check(tamper.size()==1 && tamper.get(0).data().get("IsTamper").equals("true") && pull(api,a).isEmpty(),
                "unmatched source or topic");
            pass("EVENT-006","四个公布主题支持按源及并集订阅，排除不匹配事件，非法过滤器不占名额");
            String key=null;
            long seq=0;
            for(boolean active:List.of(true,false)) {
                var alarm=model.alarm("C1","motion",active);
                model.alarm("C1","motion",active);
                var row=one(api,a,active,"Changed");
                String id=row.data().get("EventId");
                long next=Long.parseLong(row.data().get("Sequence"));
                check(next>seq && id.equals(alarm.path("eventId").asText()) && (active || id.equals(key))
                    && row.utc().equals(alarm.path("time").asText()),"alarm metadata");
                seq=next;
                key=id;
                check(pull(api,a).isEmpty() && pull(peer,b).isEmpty(),"duplicate or cross-device event");
                event(api,a,"tev:SetSynchronizationPoint","",200);
                one(api,a,active,"Initialized");
            }
            pass("EVENT-007","运动激活与恢复后分别同步，收到真实属性值为真及假的 Initialized 消息");
            pass("EVENT-008","D7 激活与恢复共享告警标识，领域来源、UTC 与序号匹配，重复动作及 D8 无额外消息");
            for(int i=0;i<18;i++) model.alarm("C1","motion",i%2==0);
            List<DetailedNotification> first=pull(api,a), last=pull(api,a);
            check(first.size()==16 && last.size()==2 && Long.parseLong(first.get(15).data().get("Sequence"))
                < Long.parseLong(last.get(0).data().get("Sequence")),"MessageLimit batching");
            for(int i=0;i<66;i++) model.alarm("C1","motion",i%2==0);
            check(api.droppedCount()==2,"bounded queue");
            pull(api,a,"PT0S",409);
            event(api,a,"tev:SetSynchronizationPoint","",200);
            one(api,a,false,"Initialized");
            var pending=new FutureTask<>(()->pull(api,a,"PT5S",404));
            Thread reader=new Thread(pending,"mock-pull");
            reader.start();
            long deadline=System.nanoTime()+2_000_000_000L;
            while(reader.getState()!=Thread.State.TIMED_WAITING && System.nanoTime()-deadline<0) Thread.yield();
            pull(api,a,"PT0S",409);
            model.alarm("C1","tamper",false);
            check(pull(api,union).size()==1,"unrelated subscription blocked");
            event(api,a,"wsnt:Unsubscribe","",200);
            pending.get(2,TimeUnit.SECONDS);
            check(api.subscriptionCount()==1,"cancelled the wrong subscription");
            pass("EVENT-009","上限 17 时分 16 和 2 条有序返回，溢出可观测并可同步，取消长拉取不阻塞其他订阅");
        }
    }

    static void verify() throws Exception {
        var suite=new OnvifControlContracts();
        suite.poses();
        lifecycle();
        suite.properties();
    }
}
