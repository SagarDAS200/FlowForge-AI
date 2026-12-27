package com.flowforge;
import com.fasterxml.jackson.databind.*;
import org.springframework.stereotype.Component;
import java.util.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

@Component
public class Json {
    private final ObjectMapper mapper;
    public Json(ObjectMapper mapper){this.mapper=mapper;}
    public String write(Object value){
        try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException("Invalid JSON",e);}
    }
    public JsonNode read(Object value){
        try{return mapper.readTree(value.toString());}catch(Exception e){throw new IllegalArgumentException("Invalid stored JSON",e);}
    }
    public static String hash(String value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    public Object normalize(JsonNode value){
        if(value.isObject()){
            Map<String,Object> m=new TreeMap<>(); value.fields().forEachRemaining(e->m.put(e.getKey(),normalize(e.getValue()))); return m;
        }
        if(value.isArray()){List<Object> a=new ArrayList<>();value.forEach(n->a.add(normalize(n)));return a;}
        return value;
    }
}
