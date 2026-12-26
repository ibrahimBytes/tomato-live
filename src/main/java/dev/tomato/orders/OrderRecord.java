package dev.tomato.orders;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record OrderRecord(UUID id, String status, BigDecimal total,
        @JsonProperty("customer_id") UUID customerId, @JsonProperty("restaurant_id") UUID restaurantId,
        @JsonProperty("rider_id") UUID riderId, boolean paid,
        @JsonProperty("pickup_lat") double pickupLat, @JsonProperty("pickup_lng") double pickupLng,
        @JsonProperty("drop_lat") double dropLat, @JsonProperty("drop_lng") double dropLng,
        @JsonProperty("created_at") OffsetDateTime createdAt,
        @JsonProperty("updated_at") OffsetDateTime updatedAt,
        @JsonIgnore String requestHash) {}
