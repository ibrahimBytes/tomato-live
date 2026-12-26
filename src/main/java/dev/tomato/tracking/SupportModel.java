package dev.tomato.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component
public class SupportModel {
    public enum Intent { LOCATION, DELAY }
    public record Decision(Intent intent, boolean modelUsed) {}
    private final String url, key, model;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public SupportModel(@Value("${tomato.ai-base-url}") String url,
                        @Value("${tomato.ai-api-key}") String key,
                        @Value("${tomato.ai-model}") String model,
                        ObjectMapper json) {
        this.url=url.replaceAll("/+$","");
        this.key=key; this.model=model; this.json=json;
    }

    public Decision decide(String question) {
        Intent fallback=question.toLowerCase(Locale.ROOT).matches("(?s).*(late|delay|waiting|long|why).*")
            ? Intent.DELAY : Intent.LOCATION;
        if(key.isBlank()) return new Decision(fallback,false);
        try {
            var function=Map.of("name","get_order_status","description",
                "Read status, approximate ETA and classified delay from the authenticated order. Select the user's intent.",
                "parameters", Map.of("type","object","properties",Map.of("intent",Map.of("type","string","enum",List.of("LOCATION","DELAY"))),
                    "required",List.of("intent"),"additionalProperties",false));
            var body=Map.of("model",model,"messages",List.of(
                Map.of("role","system","content","Always invoke get_order_status once. Choose LOCATION or DELAY. Do not invent order data. The server executes the tool and renders the facts."),
                Map.of("role","user","content",question)),
                "tools",List.of(Map.of("type","function","function",function)),
                "tool_choice",Map.of("type","function","function",Map.of("name","get_order_status")));
            var req=HttpRequest.newBuilder(URI.create(url+"/chat/completions"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type","application/json").header("Authorization","Bearer "+key)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var res=http.send(req,HttpResponse.BodyHandlers.ofString());
            if(res.statusCode()/100!=2) return new Decision(fallback,false);
            JsonNode call=json.readTree(res.body()).path("choices").path(0).path("message").path("tool_calls").path(0).path("function");
            if(!"get_order_status".equals(call.path("name").asText())) return new Decision(fallback,false);
            Intent intent=Intent.valueOf(json.readTree(call.path("arguments").asText()).path("intent").asText());
            return new Decision(intent,true);
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Decision(fallback,false);
        } catch(Exception e) {
            return new Decision(fallback,false);
        }
    }
}
