package dev.tomato.orders;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tomato.common.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

record OrderInput(UUID restaurantId, BigDecimal total, double pickupLat, double pickupLng,
                  double dropLat, double dropLng) {

    static OrderInput parse(JsonNode body) {
        if (body == null || !body.isObject()) throw ApiException.badRequest("Expected an order JSON object");
        UUID restaurantId = uuid(first(body, "restaurant_id", "restaurantId"), "restaurant_id");
        return new OrderInput(restaurantId, money(first(body, "total", "amount"), "total"),
                coord(body, true, true), coord(body, true, false),
                coord(body, false, true), coord(body, false, false));
    }

    static JsonNode first(JsonNode node, String... keys) {
        if (node == null) return null;
        for (String key: keys) {
            JsonNode value = node.get(key);
            if (value != null && !value.isNull()) return value;
        }
        return null;
    }

    static UUID uuid(JsonNode node, String name) {
        if (node == null || !node.isTextual() || !node.textValue().matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
            throw ApiException.badRequest(name + " must be a UUID");
        try { return UUID.fromString(node.textValue()); }
        catch (IllegalArgumentException e) { throw ApiException.badRequest(name + " must be a UUID"); }
    }

    static BigDecimal money(JsonNode node, String name) {
        if (node == null || !(node.isNumber() || node.isTextual()))
            throw ApiException.badRequest(name + " must be a monetary amount");
        try {
            String text = node.asText();
            if (text.length() > 40) throw new ArithmeticException();
            BigDecimal number = new BigDecimal(text);
            if (number.signum() < 0 || (long) number.precision() - number.scale() > 10
                    || number.scale() < -10 || number.scale() > 40) throw new ArithmeticException();
            return number.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException | NumberFormatException e) {
            throw ApiException.badRequest(name + " must be nonnegative with at most 10 integer and 2 decimal digits");
        }
    }

    private static double coord(JsonNode body, boolean pickup, boolean lat) {
        String suffix = lat ? "lat" : "lng";
        String full = lat ? "latitude" : "longitude";
        JsonNode nested = pickup ? first(body, "pickup", "pickup_location", "pickupLocation", "restaurant_location", "restaurantLocation")
                : first(body, "dropoff", "drop", "dropoff_location", "dropoffLocation", "drop_location", "delivery_location", "deliveryLocation", "customer_location", "customerLocation");
        JsonNode node = first(nested, suffix, full, lat ? "latitude" : "lon");
        String cap = lat ? "Lat" : "Lng";
        if (node == null) node = pickup
                ? first(body, "pickup_" + suffix, "pickup_" + full, "pickup" + cap, "restaurant_" + suffix, "restaurant" + cap)
                : first(body, "drop_" + suffix, "drop_" + full, "dropoff_" + suffix, "dropoff_" + full,
                    "drop" + cap, "dropoff" + cap, "delivery_" + suffix, "delivery" + cap, "customer_" + suffix, "customer" + cap);
        if (node == null || !node.isNumber())
            throw ApiException.badRequest("Missing numeric " + (pickup ? "pickup_" : "drop_") + suffix);
        double value = node.doubleValue(), limit = lat ? 90d : 180d;
        if (!Double.isFinite(value) || value < -limit || value > limit)
            throw ApiException.badRequest("Invalid coordinate " + suffix);
        return value == 0d ? 0d : value;
    }

    String requestHash() {
        // The normalized payload is hashed, so JSON spelling or key order does not change idempotency.
        String canonical = restaurantId + "|" + total.toPlainString() + "|" + pickupLat + "|" + pickupLng
                + "|" + dropLat + "|" + dropLng;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
