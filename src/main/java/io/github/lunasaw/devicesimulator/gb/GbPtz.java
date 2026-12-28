package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import java.util.ArrayList;
import static io.github.lunasaw.devicesimulator.gb.GbXml.*;

/** GB/T 28181-2022 A.3 byte fields; the same physical PTZ model also serves other adapters. */
final class GbPtz {
    static ObjectNode decode(String hex) {
        if (!hex.matches("[0-9a-fA-F]{16}")) throw invalid();
        var ptz = PTZInstructionFormat.fromHexString(hex);
        if (!ptz.isValid() || ptz.getCombinationCode1()!=15 || ptz.getFullAddress()!=1) throw invalid();
        int key = Byte.toUnsignedInt(ptz.getInstructionCode());
        int x = Byte.toUnsignedInt(ptz.getData1()), y = Byte.toUnsignedInt(ptz.getData2());
        int z = ptz.getData3();
        if (key==0) return object().put("action","stop");
        if (key<64) return object().put("action","move").put("pan",axis(key,x,255))
                .put("tilt",axis(key>>2,-y,255)).put("zoom",axis(key>>4,z,15));
        if (key<80) return object().put("action","lens").put("focus",axis(key,x,255)).put("iris",axis(key>>2,y,255));
        var args = object();
        return switch (key) {
            case 0x81,0x82,0x83 -> args.put("action",key==129?"presetSet":key==130?"presetGoto":"presetDelete").put("presetId",y);
            case 0x84,0x85 -> args.put("action",key==132?"cruiseAdd":"cruiseDelete").put("group",x).put("presetId",y);
            case 0x86,0x8a -> args.put("action",key==134?"cruiseSpeed":"scanSpeed").put("group",x).put("speed",y+(z<<8));
            case 0x87 -> args.put("action","cruiseDwell").put("group",x).put("dwell",y+(z<<8));
            case 0x88 -> args.put("action","cruise").put("group",x);
            case 0x89 -> args.put("action",switch (y) {
                case 0 -> "scan"; case 1 -> "scanLeft"; case 2 -> "scanRight"; default -> throw invalid();
            }).put("group",x);
            case 0x8c,0x8d -> args.put("action","aux").put("number",x).put("enabled",key==140);
            default -> throw new UnsupportedOperationException();
        };
    }

    private static double axis(int command,int value,int max) {
        return switch(command&3) {
            case 0 -> 0;
            case 1 -> (double)value/max;
            case 2 -> -(double)value/max;
            default -> throw invalid();
        };
    }

    static String position(JsonNode ptz) {
        return tag("Pan",180*ptz.path("pan").asDouble())+tag("Tilt",90*ptz.path("tilt").asDouble())
                +tag("Zoom",1+ptz.path("zoom").asDouble()*3);
    }

    static String read(GbXml query,JsonNode ptz) {
        if (!ptz.isObject()) throw new UnsupportedOperationException();
        var items = new ArrayList<String>();
        switch (query.command()) {
            case "PresetQuery":
                for (var p : ptz.path("presets")) items.add("<Item>"+tag("PresetID",p.path("presetId").asInt())
                        +tag("PresetName",text(p,"name"))+"</Item>");
                // 空列表也必须显式携带总数和本页条数，不能把空结果与缺失响应混淆。
                return tag("SumNum",items.size())+(items.isEmpty()?"<PresetList Num=\"0\"/>":list("PresetList",items));
            case "PTZPosition": return position(ptz);
            case "HomePositionQuery":
                var home=ptz.path("home");

                return "<HomePosition>"+tag("Enabled",home.path("enabled").asBoolean()?1:0)
                        +tag("ResetTime",home.path("resetTime").asInt())+tag("PresetIndex",home.path("presetId").asInt())+"</HomePosition>";
            case "CruiseTrackListQuery":
                for (var cruise : ptz.path("cruises")) {
                    int group=cruise.path("group").asInt();
                    items.add("<CruiseTrack>"+tag("Number",group)+tag("Name","Cruise "+group)+"</CruiseTrack>");
                }
                return tag("SumNum",items.size())+list("CruiseTrackList",items);
            case "CruiseTrackQuery":
                int group=query.number("Number",-1);
                for (var cruise : ptz.path("cruises")) if (cruise.path("group").asInt()==group) {
                    // 86H 的控制速度值可超出 A.2.6.14 的应答范围，保留原始运动设置，仅限制读回档位。
                    int speed=Math.max(1,Math.min(15,cruise.path("speed").asInt(64)));
                    for (var point : cruise.path("points")) items.add("<CruisePoint>"+tag("PresetIndex",point.asInt())
                            +tag("StayTime",cruise.path("dwell").asInt(2))+tag("Speed",speed)+"</CruisePoint>");
                    return tag("Number",group)+tag("Name","Cruise "+group)+tag("SumNum",items.size())+list("CruisePointList",items);
                }
                throw invalid();
            default: throw new UnsupportedOperationException();
        }
    }
}
