package dev.tomato.tracking;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

@Service
public class TrackingService {
    private final JdbcTemplate db;
    private static final double SPEED_KPH = 20;
    public TrackingService(JdbcTemplate db) { this.db = db; }

    public record Location(double lat, double lng, Instant timestamp) {}

    public record Snapshot(UUID id, String status, UUID riderId, Location riderLocation,
                           Long etaSeconds, String delayReason, boolean late) {
        @JsonProperty("order_id") public UUID orderId() { return id; }
        @JsonProperty("rider_id") public UUID riderId() { return riderId; }
        @JsonProperty("rider_location") public Location riderLocation() { return riderLocation; }
        @JsonProperty("eta_seconds") public Long etaSeconds() { return etaSeconds; }
        @JsonProperty("delay_reason") public String delayReason() { return delayReason; }
    }

    public Snapshot authorized(UUID orderId, Actor actor) {
        actor.require("CUSTOMER", "ADMIN");
        return db.query("""
            SELECT o.*, r.latitude, r.longitude, r.last_ping, clock_timestamp() AS server_now
            FROM orders o LEFT JOIN riders r ON r.id=o.rider_id WHERE o.id=?
            """, (rs, i) -> {
                actor.requireOwner(rs.getObject("customer_id", UUID.class));
                return read(rs);
            }, orderId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Order not found"));
    }

    public UUID latestOrder(Actor actor) {
        actor.require("CUSTOMER");
        return db.query("SELECT id FROM orders WHERE customer_id=? ORDER BY created_at DESC LIMIT 1",
            (rs,i) -> rs.getObject("id", UUID.class), actor.id())
            .stream().findFirst().orElseThrow(() -> ApiException.notFound("Order not found"));
    }

    java.util.Map<UUID, Snapshot> snapshots(java.util.Set<UUID> orderIds) {
        var snapshots = new java.util.HashMap<UUID, Snapshot>();
        if (orderIds.isEmpty()) return snapshots;
        String placeholders = String.join(",", java.util.Collections.nCopies(orderIds.size(), "?"));
        db.query("""
            SELECT o.*, r.latitude, r.longitude, r.last_ping, clock_timestamp() AS server_now
            FROM orders o LEFT JOIN riders r ON r.id=o.rider_id WHERE o.id IN (
            """ + placeholders + ")", rs -> {
                Snapshot snap = read(rs);
                snapshots.put(snap.id(), snap);
            }, orderIds.toArray());
        return snapshots;
    }

    private static Snapshot read(ResultSet r) throws SQLException {
        UUID id = r.getObject("id", UUID.class);
        UUID riderId = r.getObject("rider_id", UUID.class);
        String status = r.getString("status");
        Instant now = r.getTimestamp("server_now").toInstant();
        long age = Math.max(0, now.getEpochSecond() - r.getTimestamp("updated_at").toInstant().getEpochSecond());
        var ping = r.getTimestamp("last_ping");
        Double lat = r.getObject("latitude", Double.class);
        Double lng = r.getObject("longitude", Double.class);
        boolean fresh = ping != null && now.minusSeconds(60).isBefore(ping.toInstant());
        Location location = fresh && lat != null && lng != null && riderId != null
            ? new Location(lat,lng,ping.toInstant()) : null;
        String reason = delayReason(status, r.getBoolean("paid"), riderId != null, fresh, age);
        Long eta = null;
        if ("DELIVERED".equals(status)) eta = 0L;
        if (location != null && !"DELIVERED".equals(status) && !"CANCELLED".equals(status)) {
            double destLat = r.getDouble("drop_lat"), destLng = r.getDouble("drop_lng");
            double distance;
            if ("PICKED_UP".equals(status)) {
                distance = km(lat,lng,destLat,destLng);
            } else {
                double pickupLat = r.getDouble("pickup_lat"), pickupLng = r.getDouble("pickup_lng");
                distance = km(lat,lng,pickupLat,pickupLng)+km(pickupLat,pickupLng,destLat,destLng);
            }
            eta = Math.max(1L, Math.round(3600 * distance / SPEED_KPH));
        }
        boolean late = reason.endsWith("_DELAY") || "RIDER_OFFLINE".equals(reason);
        return new Snapshot(id,status,riderId,location,eta,reason,late);
    }

    static String delayReason(String status, boolean paid, boolean assigned, boolean fresh, long age) {
        if ("CANCELLED".equals(status) || "DELIVERED".equals(status)) return "NONE";
        if (!paid) return age >= 180 ? "PAYMENT_DELAY" : "AWAITING_PAYMENT";
        return switch(status) {
            case "PLACED" -> age >= 180 ? "RESTAURANT_ACCEPTANCE_DELAY" : "AWAITING_ACCEPTANCE";
            case "ACCEPTED" -> age >= 900 ? "RESTAURANT_PREPARATION_DELAY" : "PREPARING";
            case "READY" -> !assigned
                ? (age >= 60 ? "DISPATCH_DELAY" : "AWAITING_RIDER")
                : (!fresh ? "RIDER_OFFLINE" : age >= 600 ? "PICKUP_DELAY" : "RIDER_TO_PICKUP");
            case "PICKED_UP" -> !fresh ? "RIDER_OFFLINE" : age >= 1800 ? "DELIVERY_DELAY" : "IN_TRANSIT";
            default -> "UNKNOWN";
        };
    }

    static double km(double lat1, double lng1, double lat2, double lng2) {
        double a = Math.pow(Math.sin(Math.toRadians(lat2-lat1)/2),2)
                 + Math.cos(Math.toRadians(lat1))*Math.cos(Math.toRadians(lat2))
                 * Math.pow(Math.sin(Math.toRadians(lng2-lng1)/2),2);
        return 6371 * 2 * Math.asin(Math.sqrt(Math.min(1, Math.max(0,a))));
    }
}
