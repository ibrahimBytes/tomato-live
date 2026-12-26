package dev.tomato.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SupportModelTest {
    @Test void configuredProviderToolCallAndUnconfiguredFallback() throws Exception {
        var recorded = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/chat/completions", exchange -> {
            recorded.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                {"choices":[{"message":{"tool_calls":[{"type":"function","function":{
                  "name":"get_order_status","arguments":"{\\"intent\\":\\"DELAY\\"}"
                }}]}}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,response.length);
            try(var stream=exchange.getResponseBody()) { stream.write(response); }
        });
        server.start();
        try {
            var configured = new SupportModel("http://127.0.0.1:"+server.getAddress().getPort()+"/v1",
                "test-key","test-model",new ObjectMapper());
            var decision = configured.decide("Why is my order late?");
            assertTrue(decision.modelUsed());
            assertEquals(SupportModel.Intent.DELAY,decision.intent());
            assertTrue(recorded.get().contains("get_order_status"));
            assertTrue(recorded.get().contains("tool_choice"));
            var fallback = new SupportModel("http://127.0.0.1:1/v1","","unused",new ObjectMapper());
            assertFalse(fallback.decide("Where is my order?").modelUsed());
            assertEquals(SupportModel.Intent.LOCATION,fallback.decide("Where is my order?").intent());
        } finally { server.stop(0); }
    }
}
