package dev.tomato.orders;

import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;
import java.util.Objects;
import java.time.OffsetDateTime;
import java.math.BigDecimal;

@Service
public class OrderService {
    private final JdbcTemplate db;
    public OrderService(JdbcTemplate db) { this.db = db; }

    private static final RowMapper<OrderRecord> MAPPER = (rs, i) -> new OrderRecord(
            rs.getObject("id", UUID.class), rs.getString("status"), rs.getBigDecimal("total"),
            rs.getObject("customer_id", UUID.class), rs.getObject("restaurant_id", UUID.class),
            rs.getObject("rider_id", UUID.class), rs.getBoolean("paid"), rs.getDouble("pickup_lat"),
            rs.getDouble("pickup_lng"), rs.getDouble("drop_lat"), rs.getDouble("drop_lng"),
            rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
            rs.getString("request_hash"));

    public record Created(OrderRecord order, boolean newlyCreated) {}

    @Transactional
    public Created create(Actor actor, String key, OrderInput input) {
        actor.require("CUSTOMER");
        if (key == null || key.isBlank() || key.length() > 200)
            throw ApiException.badRequest("Idempotency-Key is required and must be at most 200 characters");
        String hash = input.requestHash();
        // A unique index arbitrates concurrent requests. The loser observes the committed row.
        var existing = db.query("SELECT * FROM orders WHERE customer_id=? AND idempotency_key=?", MAPPER, actor.id(), key);
        if (!existing.isEmpty()) return reused(existing.getFirst(), hash);
        Boolean restaurantValid = db.queryForObject("SELECT EXISTS(SELECT 1 FROM actors WHERE id=? AND role='RESTAURANT')",
                Boolean.class, input.restaurantId());
        if (!Boolean.TRUE.equals(restaurantValid)) throw ApiException.badRequest("Unknown restaurant");
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
              INSERT INTO orders(id,customer_id,restaurant_id,idempotency_key,request_hash,status,total,pickup_lat,pickup_lng,drop_lat,drop_lng)
              VALUES(?,?,?,?,?,'PLACED',?,?,?,?,?) ON CONFLICT(customer_id,idempotency_key) DO NOTHING
              """, id, actor.id(), input.restaurantId(), key, hash, input.total(), input.pickupLat(),
              input.pickupLng(), input.dropLat(), input.dropLng());
        if (inserted == 1) return new Created(find(id, false), true);
        OrderRecord winner = db.queryForObject("SELECT * FROM orders WHERE customer_id=? AND idempotency_key=?",
                MAPPER, actor.id(), key);
        return reused(Objects.requireNonNull(winner), hash);
    }

    private Created reused(OrderRecord existing, String hash) {
        if (!hash.equals(existing.requestHash())) throw ApiException.conflict("Idempotency-Key already used for a different order");
        return new Created(existing, false);
    }

    public OrderRecord get(Actor actor, UUID id) {
        OrderRecord order = find(id, false);
        if (!canRead(actor, order)) throw ApiException.forbidden("Order does not belong to this actor");
        return order;
    }

    private boolean canRead(Actor actor, OrderRecord order) {
        return switch (actor.role()) {
            case "ADMIN" -> true;
            case "CUSTOMER" -> actor.id().equals(order.customerId());
            case "RESTAURANT" -> actor.id().equals(order.restaurantId());
            case "RIDER" -> actor.id().equals(order.riderId()) || Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM offers WHERE order_id=? AND rider_id=? AND status='PENDING' AND expires_at>clock_timestamp())",
                    Boolean.class, order.id(), actor.id()));
            default -> false;
        };
    }

    @Transactional
    public OrderRecord changeStatus(Actor actor, UUID id, String rawTarget) {
        OrderState target = OrderState.parse(rawTarget);
        OrderRecord order = find(id, true);
        authorizeTransition(actor, order, target);
        OrderState prior = OrderState.valueOf(order.status());
        if (!prior.canTransitionTo(target, order.paid(), order.riderId() != null))
            throw ApiException.conflict("Illegal order transition " + prior + " -> " + target);

        // Global lock order: order row -> offer rows -> rider row.
        if (target == OrderState.CANCELLED) {
            db.update("UPDATE offers SET status='CANCELLED' WHERE order_id=? AND status IN ('PENDING','ACCEPTED')", id);
            db.update("DELETE FROM dispatch_jobs WHERE order_id=?", id);
        }
        if ((target == OrderState.DELIVERED || target == OrderState.CANCELLED) && order.riderId() != null) {
            int count = db.update("UPDATE riders SET active_count=active_count-1 WHERE id=? AND active_count>0", order.riderId());
            if (count != 1) throw ApiException.conflict("Rider capacity state inconsistent");
        }
        db.update("UPDATE orders SET status=?,updated_at=clock_timestamp() WHERE id=?", target.name(), id);
        if (target == OrderState.READY) {
            db.update("INSERT INTO dispatch_jobs(order_id,run_after) VALUES(?,clock_timestamp()) ON CONFLICT(order_id) DO NOTHING", id);
            db.update("INSERT INTO event_outbox(kind,order_id) VALUES('ORDER_READY',?)", id);
        }
        return find(id, false);
    }

    private void authorizeTransition(Actor actor, OrderRecord order, OrderState target) {
        boolean allowed = switch (actor.role()) {
            case "ADMIN" -> true;
            case "CUSTOMER" -> actor.id().equals(order.customerId()) && target == OrderState.CANCELLED;
            case "RESTAURANT" -> actor.id().equals(order.restaurantId())
                    && (target == OrderState.ACCEPTED || target == OrderState.READY || target == OrderState.CANCELLED);
            case "RIDER" -> actor.id().equals(order.riderId())
                    && (target == OrderState.PICKED_UP || target == OrderState.DELIVERED);
            default -> false;
        };
        if (!allowed) throw ApiException.forbidden("Actor cannot perform this transition");
    }

    private OrderRecord find(UUID id, boolean lock) {
        var rows = db.query("SELECT * FROM orders WHERE id=?" + (lock ? " FOR UPDATE" : ""), MAPPER, id);
        if (rows.isEmpty()) throw ApiException.notFound("Order not found");
        return rows.getFirst();
    }

    @Transactional
    public PaymentResult succeedPayment(String eventId, UUID orderId, BigDecimal amount) {
        OrderRecord order = find(orderId, true);
        if (amount.compareTo(order.total()) != 0) throw ApiException.badRequest("Payment amount does not match order");
        var existing = db.query("SELECT order_id FROM payment_events WHERE event_id=?",
                (rs,i)->rs.getObject("order_id",UUID.class), eventId);
        if (!existing.isEmpty()) {
            if (!orderId.equals(existing.getFirst())) throw ApiException.conflict("Event ID reused for different order");
            return new PaymentResult(orderId, true);
        }
        if (order.status().equals("CANCELLED")) throw ApiException.conflict("Cannot pay a cancelled order");
        int inserted = db.update("INSERT INTO payment_events(event_id,order_id) VALUES(?,?) ON CONFLICT(event_id) DO NOTHING",
                eventId, orderId);
        if (inserted == 0) {
            UUID prior = db.queryForObject("SELECT order_id FROM payment_events WHERE event_id=?", UUID.class, eventId);
            if (!orderId.equals(prior)) throw ApiException.conflict("Event ID reused for different order");
            return new PaymentResult(orderId, true);
        }
        if (!order.paid()) db.update("UPDATE orders SET paid=true,updated_at=clock_timestamp() WHERE id=?", orderId);
        return new PaymentResult(orderId, false);
    }

    public record PaymentResult(UUID orderId, boolean duplicate) {}
}
