package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.sip.header.ContentTypeHeader;
import javax.sip.message.Request;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Set;

/** MANSCDP envelope. Keep ids and SN as strings and reject ambiguous, repeated scalar fields. */
record GbXml(String root,String command,String sn,String target,ObjectNode fields) {
    static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }
    static String text(JsonNode node,String key) { return node.path(key).asText(""); }

    static GbXml read(Request request,Charset encoding) throws Exception {
        byte[] bytes = request.getRawContent();
        if (!(request.getHeader(ContentTypeHeader.NAME) instanceof ContentTypeHeader type)
                || !"application".equalsIgnoreCase(type.getContentType())
                || !"MANSCDP+xml".equalsIgnoreCase(type.getContentSubType())
                || bytes==null || bytes.length==0 || bytes.length>8192) throw invalid();
        String xml = encoding.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD,false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false);
        XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(xml));
        try {
            if (reader.nextTag()!=XMLStreamConstants.START_ELEMENT) throw invalid();
            String root = reader.getLocalName();
            String declared = reader.getCharacterEncodingScheme();
            if (declared!=null && !Charset.forName(declared).equals(encoding)) throw invalid();
            if (!Set.of("Query","Control","Notify","Response").contains(root)) throw invalid();
            JsonNode content = element(reader,0);
            while (reader.hasNext()) {
                int token = reader.next();
                if (token!=XMLStreamConstants.END_DOCUMENT && !reader.isWhiteSpace()) throw invalid();
            }
            String command = text(content,"CmdType");
            String sn = text(content,"SN");
            String id = text(content,"Broadcast".equals(command) ? "TargetID" : "DeviceID");
            if (!command.matches("[A-Za-z]{1,40}") || !sn.matches("[0-9]{1,10}") || !id.matches("[0-9]{20}"))
                throw invalid();
            return new GbXml(root,command,sn,id,(ObjectNode)content);
        } finally {
            reader.close();
        }
    }

    private static JsonNode element(XMLStreamReader reader,int depth) throws Exception {
        if (depth>6 || reader.getNamespaceURI()!=null) throw invalid();
        var node = object();
        var chars = new StringBuilder();
        while (reader.hasNext()) {
            switch (reader.next()) {
                case XMLStreamConstants.START_ELEMENT -> {
                    String name = reader.getLocalName();
                    JsonNode value = element(reader,depth+1);
                    if (Set.of("TimeSegment","RecordSchedule").contains(name)) node.withArray(name).add(value);
                    else if (node.has(name)) throw invalid();
                    else node.set(name,value);
                }
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> chars.append(reader.getText());
                case XMLStreamConstants.END_ELEMENT -> {
                    if (node.isEmpty()) return JsonNodeFactory.instance.textNode(chars.toString().strip());
                    if (!chars.toString().isBlank()) throw invalid();
                    return node;
                }
                case XMLStreamConstants.COMMENT -> { }
                default -> throw invalid();
            }
        }
        throw invalid();
    }

    static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid GB command"); }

    int number(String key,int fallback) { return number(fields,key,fallback); }
    static int number(JsonNode fields,String key,int fallback) {
        if (!fields.has(key)) return fallback;
        String value = text(fields,key);
        if (!value.matches("[0-9]{1,9}")) throw invalid();
        return Integer.parseInt(value);
    }

    static String tag(String key,Object value) {
        String body = value.toString().replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
        return "<"+key+">"+body+"</"+key+">";
    }
    static String list(String name,List<String> items) {
        return items.isEmpty() ? "" : "<"+name+" Num=\""+items.size()+"\">"+String.join("",items)+"</"+name+">";
    }
    static String frame(String root,String command,String sn,String id,String body) {
        return "<"+root+">"+tag("CmdType",command)+tag("SN",sn)+tag("DeviceID",id)+body+"</"+root+">";
    }
    String response(String body) { return frame("Response",command,sn,target,body); }
}
