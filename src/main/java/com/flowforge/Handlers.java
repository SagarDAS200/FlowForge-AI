package com.flowforge;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.stereotype.Component;
import java.util.Locale;

@Component
public class Handlers {
    public JsonNode execute(JobStore.Claim claim){
        JsonNode input=claim.payload();
        return switch(claim.type()){
            case "echo" -> input.deepCopy();
            case "data-transform" -> {
                String text=input.path("text").asText("");
                if(text.length()>32000)throw new IllegalArgumentException("Text too long");
                String operation=input.path("operation").asText("uppercase");
                String result=switch(operation){
                    case "uppercase" -> text.toUpperCase(Locale.ROOT);
                    case "lowercase" -> text.toLowerCase(Locale.ROOT);
                    case "trim" -> text.trim();
                    case "reverse" -> new StringBuilder(text).reverse().toString();
                    default -> throw new IllegalArgumentException("Unknown transform operation");
                };
                yield JsonNodeFactory.instance.objectNode().put("text",result).put("operation",operation);
            }
            case "demo-failure" -> {
                int failUntil=input.path("failUntilAttempt").asInt(2);
                if(claim.attempt()<=failUntil)throw new RetryableFailure("Simulated transient failure");
                yield JsonNodeFactory.instance.objectNode().put("recoveredAtAttempt",claim.attempt());
            }
            default -> throw new IllegalArgumentException("Handler not enabled");
        };
    }
    static class RetryableFailure extends RuntimeException { RetryableFailure(String m){super(m);} }
}
