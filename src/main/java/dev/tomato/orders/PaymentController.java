package dev.tomato.orders;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tomato.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/payments")
public class PaymentController {
    private final OrderService service;
    private final ObjectMapper jsonMapper;
    private final String secret;

    public PaymentController(OrderService service, ObjectMapper jsonMapper,
                             @Value("${tomato.webhook-secret}") String secret) {
        this.service = service;
        this.jsonMapper = jsonMapper;
        this.secret = secret;
    }

    @PostMapping("/webhook")
    public Map<String, Object> webhook(@RequestHeader(value="X-Signature", required=false) String signature,
                                       @RequestBody byte[] raw) {
        if (raw.length > 64 * 1024) throw ApiException.badRequest("Webhook body too large");
        WebhookSignature.verify(signature, raw, secret, Instant.now());
        JsonNode json;
        try { json = jsonMapper.readTree(raw); }
        catch (IOException exception) { throw ApiException.badRequest("Invalid webhook JSON"); }
        JsonNode event = OrderInput.first(json, "id");
        if (event == null || !event.isTextual() || event.textValue().isBlank() || event.textValue().length() > 200)
            throw ApiException.badRequest("Invalid event id");
        JsonNode type = OrderInput.first(json, "type");
        if (type == null || !type.isTextual() || !"payment.succeeded".equals(type.textValue()))
            throw ApiException.badRequest("Unsupported event type");
        JsonNode data = OrderInput.first(json, "data");
        UUID orderId = OrderInput.uuid(OrderInput.first(data, "order_id"), "data.order_id");
        BigDecimal amount = OrderInput.money(OrderInput.first(data, "amount"), "data.amount");
        OrderService.PaymentResult result = service.succeedPayment(event.textValue(), orderId, amount);
        return Map.of("received", true, "duplicate", result.duplicate(), "order_id", orderId);
    }
}
