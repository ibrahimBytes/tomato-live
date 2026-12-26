package dev.tomato.orders;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tomato.common.ApiException;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

class OrderDomainTest {
    @Test void legalTransitionsDoNotSkipOrRequireUnpaidAcceptance() {
        assertFalse(OrderState.PLACED.canTransitionTo(OrderState.ACCEPTED, false, false));
        assertTrue(OrderState.PLACED.canTransitionTo(OrderState.ACCEPTED, true, false));
        assertFalse(OrderState.PLACED.canTransitionTo(OrderState.READY, true, false));
        assertTrue(OrderState.ACCEPTED.canTransitionTo(OrderState.READY, true, false));
        assertFalse(OrderState.READY.canTransitionTo(OrderState.PICKED_UP, true, false));
        assertTrue(OrderState.READY.canTransitionTo(OrderState.PICKED_UP, true, true));
        assertTrue(OrderState.PICKED_UP.canTransitionTo(OrderState.DELIVERED, true, true));
        assertFalse(OrderState.DELIVERED.canTransitionTo(OrderState.CANCELLED, true, true));
        assertFalse(OrderState.PICKED_UP.canTransitionTo(OrderState.CANCELLED, true, true));
        assertTrue(OrderState.READY.canTransitionTo(OrderState.CANCELLED, true, true));
    }

    @Test void signatureDependsOnExactPayloadAndTime() {
        Instant now = Instant.parse("2026-12-26T10:00:00Z");
        byte[] body = "{\"id\":\"event\",\"amount\":500}".getBytes(StandardCharsets.UTF_8);
        String timestamp = Long.toString(now.getEpochSecond());
        String header = "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(WebhookSignature.sign(timestamp, body, "secret"));
        assertDoesNotThrow(()->WebhookSignature.verify(header,body,"secret",now));
        assertThrows(ApiException.class, ()->WebhookSignature.verify(header,body,"wrong-secret",now));
        assertThrows(ApiException.class, ()->WebhookSignature.verify(header,"{}".getBytes(StandardCharsets.UTF_8),"secret",now));
        assertThrows(ApiException.class, ()->WebhookSignature.verify(header,body,"secret",now.plusSeconds(301)));
    }

    @Test void canonicalRequestHashAndCoordinateValidation() throws Exception {
        ObjectMapper mapper=new ObjectMapper();
        String id="5515efe7-4f87-4ce7-8e8d-4902473d24b1";
        OrderInput a=OrderInput.parse(mapper.readTree("{\"restaurant_id\":\""+id+"\",\"total\":12.5,\"pickup\":{\"lat\":13,\"lng\":79},\"dropoff\":{\"lat\":13.1,\"lng\":79.1}}"));
        OrderInput b=OrderInput.parse(mapper.readTree("{\"drop_lat\":13.1,\"drop_lng\":79.1,\"restaurantId\":\""+id+"\",\"amount\":12.50,\"pickup_lat\":13,\"pickup_lng\":79}"));
        assertEquals(a.requestHash(),b.requestHash());
        assertThrows(ApiException.class, ()->OrderInput.parse(mapper.readTree("{\"restaurant_id\":\""+id+"\",\"total\":12.456,\"pickup_lat\":13,\"pickup_lng\":79,\"drop_lat\":13,\"drop_lng\":79}")));
        assertThrows(ApiException.class, ()->OrderInput.parse(mapper.readTree("{\"restaurant_id\":\""+id+"\",\"total\":12,\"pickup_lat\":110,\"pickup_lng\":79,\"drop_lat\":13,\"drop_lng\":79}")));
    }
}
