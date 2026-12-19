package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import io.github.lunasaw.devicesimulator.gb.GbBinding;
import io.github.lunasaw.devicesimulator.gb.GbBindings;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.devicesimulator.onvif.OnvifBinding;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;
import static java.nio.file.StandardOpenOption.*;

/** Serialized configuration commits. No SIP secrets, leases or live state are persisted. */
final class Devices implements AutoCloseable {
    static final String DEVICE = "deviceId name model kind serial gbId gbTarget onvifTarget channels";
    static final String BASIC = "name expiration heartbeatInterval heartbeatCount";
    final Path dir;
    final Properties props;
    private final FileChannel owner;
    interface SnapshotStore {
        ObjectNode load() throws IOException;
        void save(ObjectNode next) throws IOException;
    }
    private final SnapshotStore store;
    private final Path file;
    private ObjectNode configs;
    private final int max;
    private final ObjectNode options = obj();

    Devices(Properties props, Path dir, boolean check) throws IOException {
        this(props,dir,check,null);
    }
    Devices(Properties props,Path dir,boolean check,SnapshotStore store) throws IOException {
        this.store=store;
        this.props=props;
        this.dir=dir;
        file=dir.resolve("devices.json");
        max=Integer.parseInt(props.getProperty("maxDevices","32"));
        require(max>=1 && max<=128,"maxDevices");
        options.put("maxDevices",max);
        for (String key : List.of("gb","onvif","route","source")) {
            Set<String> names=new TreeSet<>();
            if(key.equals("source")) names.addAll(List.of("synthetic","red","green","blue","hevc"));
            for(String prop:props.stringPropertyNames()) if(prop.startsWith(key+".")) {
                String name=prop.split("\\.",-1)[1];
                require(name.matches("[a-zA-Z0-9_-]{1,48}"), "alias");
                names.add(name);
            }
            options.set(key,JSON.valueToTree(names));
        }
        ObjectNode targets=options.putObject("targets");
        for(String protocol:List.of("gb","onvif")) {
            ObjectNode aliases=targets.putObject(protocol);
            for(JsonNode node:options.path(protocol)) {
                String alias=node.asText(), prefix=protocol+"."+alias+".";
                ObjectNode t=aliases.putObject(alias).put("target",alias);
                if(protocol.equals("gb")) {
                    if(props.containsKey(prefix+"managedFile")) GbBinding.importManaged(props,alias);
                    GbBinding.validate(props,alias);
                    t.put("host",props.getProperty(prefix+"host","127.0.0.1"))
                     .put("port",props.getProperty(prefix+"port"))
                     .put("serverId",props.getProperty(prefix+"serverId","34020000002000000001"))
                     .put("transport",props.getProperty(prefix+"transport","udp"));
                    for(String k:List.of("additionalTargets","commandPort","profile","mediaHost","mediaMinPort","mediaMaxPort","zone"))
                        if(props.containsKey(prefix+k)) t.put(k,props.getProperty(prefix+k));
                } else {
                    OnvifBinding.validate(props,alias);
                    t.put("bind",props.getProperty(prefix+"bind","127.0.0.1"))
                     .put("httpPort",props.getProperty(prefix+"httpPort","0"))
                     .put("channel",props.getProperty(prefix+"channel"));
                }
                t.put("authenticated",props.containsKey(prefix+"passwordFile") || props.containsKey(prefix+"managedFile"));
            }
        }
        for(JsonNode r:options.path("gb")) GbBindings.validate(props,r.asText());
        for(JsonNode r:options.path("route")) new Track(this,obj().put("ref",r.asText()));
        for(JsonNode r:options.path("source")) DeviceMedia.validate(props,r.asText());
        if(!check && store==null) {
            Files.createDirectories(dir,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            owner=FileChannel.open(dir.resolve("owner.lock"),CREATE,WRITE,LinkOption.NOFOLLOW_LINKS);
        } else owner=null;
        try {
            if(owner!=null && owner.tryLock()==null) throw new IOException("state already in use");
            if(store!=null) configs=store.load();
            boolean saved=store==null ? Files.exists(file,LinkOption.NOFOLLOW_LINKS) : configs!=null;
            if(saved && store==null) {
                require(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS),"invalid snapshot");
                configs=JSON.readValue(file.toFile(),ObjectNode.class);
            } else if(!saved) configs=initial();
            validate(configs);
            if(!check && !saved) commit(configs);
        } catch(Exception e) { close(); throw e; }
    }

    ObjectNode options() { return options.deepCopy(); }
    ObjectNode all() { return configs.deepCopy(); }
    static List<String> split(String value) {
        return value.isBlank()?List.of():List.of(value.strip().split("\\s*,\\s*",-1));
    }
    private ObjectNode initial() {
        ObjectNode all=obj();
        for(String key:split(props.getProperty("devices",""))) {
            conflict(!all.has(key),"duplicate device");
            String prefix="device."+key+".";
            ObjectNode d=obj().put("deviceId",key);
            for(String k:"name model kind serial gbId gbTarget onvifTarget".split(" "))
                if(props.containsKey(prefix+k)) d.put(k,props.getProperty(prefix+k));
            if(d.has("gbTarget") && !d.has("gbId")) {
                String managed=props.getProperty("gb."+d.path("gbTarget").asText()+".managedDeviceId");
                if(managed!=null) d.put("gbId",managed);
            }
            ArrayNode channels=d.putArray("channels");
            for(String cid:split(props.getProperty(prefix+"channels","C1"))) {
                ObjectNode c=channels.addObject().put("channelId",cid);
                for(String k:List.of("name","gbId","main","sub")) {
                    String path=prefix+cid+"."+k;
                    if(props.containsKey(path)) c.put(k,props.getProperty(path));
                }
            }
            all.set(key,normalize(d));
        }
        return all;
    }
    Properties forDevice(String id) {
        Properties copy=new Properties();
        copy.putAll(props);
        String prefix="device."+id+".archive.";
        for(String k:props.stringPropertyNames()) if(k.startsWith(prefix))
            copy.setProperty("archive."+k.substring(prefix.length()),props.getProperty(k));
        return copy;
    }

    static ObjectNode normalize(ObjectNode source) {
        ObjectNode d=source.deepCopy();
        String key=id(d,"deviceId");
        if(!d.has("kind")) d.put("kind","IPC");
        if(!d.has("serial")) d.put("serial",key);
        if(!d.has("model")) d.put("model",d.path("kind").asText());
        if(!d.has("name")) d.put("name",key);
        if(!d.has("storageId")) d.put("storageId",UUID.randomUUID().toString());
        if(!d.has("channels")) d.putArray("channels").addObject().put("channelId","C1");
        for(JsonNode item:d.path("channels")) {
            String cid=id(item,"channelId");
            ObjectNode c=(ObjectNode)item;
            if(!c.has("name")) c.put("name",cid);
            if(!c.has("main")) c.put("main","synthetic");
            if(!c.has("sub")) c.put("sub","synthetic");
        }
        d.put("expiration",integer(d,"expiration",60,86400,3600));
        d.put("heartbeatInterval",integer(d,"heartbeatInterval",1,3600,10));
        d.put("heartbeatCount",integer(d,"heartbeatCount",1,30,3));
        return d;
    }
    private void uniqueGb(JsonNode a, boolean required, Set<String> assigned) {
        if(!required && !a.has("gbId")) return;
        String wire=string(a,"gbId");
        require(wire.matches("[0-9]{20}"),"gbId");
        conflict(assigned.add(wire),"duplicate gbId");
    }
    private void validate(ObjectNode next) {
        conflict(next.size()<=max,"device limit");
        Set<String> gb=new HashSet<>(),serials=new HashSet<>(),stores=new HashSet<>();
        next.fields().forEachRemaining(entry->{
            JsonNode d=entry.getValue();
            fields(d,DEVICE+" "+BASIC+" storageId network");
            require(entry.getKey().equals(id(d,"deviceId")),"device key");
            conflict(serials.add(id(d,"serial")),"duplicate serial");
            String storage=id(d,"storageId");
            require(UUID.fromString(storage).toString().equals(storage)&&stores.add(storage),"storageId");
            string(d,"name"); string(d,"model");
            require(normalize((ObjectNode)d).equals(d),"incomplete snapshot");
            String kind=choice(d,"kind","IPC","NVR");
            JsonNode channels=d.path("channels");
            require(channels.isArray() && (kind.equals("IPC")?channels.size()==1:channels.size()<=128),"channel count");
            boolean hasGb=d.has("gbTarget");
            uniqueGb(d,hasGb,gb);
            Set<String> ids=new HashSet<>();
            for(JsonNode c:channels) {
                fields(c,"channelId gbId name main sub ptzConfig plan video");
                string(c,"name");
                conflict(ids.add(id(c,"channelId")),"duplicate channel");
                uniqueGb(c,hasGb,gb);
                String route=props.getProperty("device."+entry.getKey()+"."+id(c,"channelId")+".route");
                if(route!=null) new Track(this,obj().put("ref",route));
                for(String role:List.of("main","sub")) {
                    String ref=id(c,role);
                    authorized("source",ref);
                    DeviceMedia.validate(props,ref);
                }
            }
            DeviceMedia.validateArchive(forDevice(entry.getKey()),ids);
            for(String key:List.of("gb","onvif")) if(d.has(key+"Target")) {
                String alias=id(d,key+"Target");
                authorized(key,alias);
                if(key.equals("gb")) {
                    for(String registrar:GbBindings.targets(props,alias)) {
                        authorized("gb",registrar);
                        String bound=props.getProperty("gb."+registrar+".managedDeviceId");
                        allowed(bound==null || bound.equals(string(d,"gbId")),"managed identity mismatch");
                        conflict(!string(d,"gbId").equals(props.getProperty("gb."+registrar+".serverId","34020000002000000001")),
                                "device matches registrar");
                    }
                }
                else {
                    OnvifBinding.validate(props,alias);
                    String channel=props.getProperty("onvif."+alias+".channel");
                    require(channel==null?ids.size()==1:ids.contains(channel),"ONVIF channel");
                    require(string(d,"model").length()<=80,"model");
                    if(!Boolean.parseBoolean(props.getProperty("onvif."+alias+".extended"))
                            && !props.containsKey("onvif."+alias+".main")) {
                        JsonNode selected=channel==null?channels.get(0):find(channels,"channelId",channel);
                        for(String role:List.of("main","sub")) {
                            String ref=id(selected,role);
                            allowed(!ref.equals("hevc") && !"h265".equalsIgnoreCase(props.getProperty("source."+ref+".codec")),
                                    "Media1 requires H.264");
                        }
                    }
                }
            }
        });
    }
    void authorized(String type,String alias) {
        for(JsonNode n:options.path(type)) if(n.asText().equals(alias)) return;
        throw new Problem(422,"unknown "+type+" alias");
    }

    synchronized void change(Collection<ObjectNode> configs,String delete) {
        ObjectNode next=this.configs.deepCopy();
        for(ObjectNode d:configs) next.set(id(d,"deviceId"),d.deepCopy());
        if(delete!=null) next.remove(delete);
        validate(next);
        commit(next);
    }
    private void commit(ObjectNode next) {
        try {
            if(store!=null) {
                store.save(next.deepCopy());
                configs=next;
                return;
            }
            Path tmp=Files.createTempFile(dir,".devices-",".tmp");
            try {
                Files.write(tmp,JSON.writeValueAsBytes(next));
                try(var out=FileChannel.open(tmp,WRITE)){ out.force(true); }
                if(!JSON.readTree(tmp.toFile()).equals(next)) throw new IOException("snapshot mismatch");
                Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                configs=next;
            } finally { Files.deleteIfExists(tmp); }
        } catch(IOException ex) { throw new Problem(500,"snapshot write failed"); }
    }
    @Override public void close() throws IOException { if(owner!=null) owner.close(); }
}
