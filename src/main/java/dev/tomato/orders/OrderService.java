package dev.tomato.orders;

import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import dev.tomato.common.IdleWake;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;
import java.time.OffsetDateTime;
import java.math.BigDecimal;

@Service
public class OrderService {
    private final JdbcTemplate db;
    @Autowired private IdleWake idleWake;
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
        // One round trip for a fresh order: validate restaurant, insert and return the row.
        // The unique index arbitrates concurrent requests. A separate SELECT on conflict
        // sees the winning committed row even when the INSERT snapshot did not.
        UUID id = UUID.randomUUID();
        var inserted = db.query("""
              INSERT INTO orders(id,customer_id,restaurant_id,idempotency_key,request_hash,status,total,pickup_lat,pickup_lng,drop_lat,drop_lng)
              SELECT ?,?,?,?,?,'PLACED',?,?,?,?,?
              WHERE EXISTS(SELECT 1 FROM actors WHERE id=? AND role='RESTAURANT')
              ON CONFLICT(customer_id,idempotency_key) DO NOTHING RETURNING *
              """, MAPPER, id, actor.id(), input.restaurantId(), key, hash, input.total(), input.pickupLat(),
              input.pickupLng(), input.dropLat(), input.dropLng(), input.restaurantId());
        if (!inserted.isEmpty()) return new Created(inserted.getFirst(), true);
        var existing = db.query("SELECT * FROM orders WHERE customer_id=? AND idempotency_key=?",
                MAPPER, actor.id(), key);
        if (!existing.isEmpty()) return reused(existing.getFirst(), hash);
        throw ApiException.badRequest("Unknown restaurant");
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
        if (target == OrderState.READY) {
            // Keep the queue and outbox atomic with the transition. Both writes depend
            // on the one locked order returned by UPDATE, not on another round trip.
            OrderRecord changed = db.queryForObject("""
                    WITH changed AS (
                        UPDATE orders SET status='READY',updated_at=clock_timestamp()
                        WHERE id=? RETURNING *
                    ), queued AS (
                        INSERT INTO dispatch_jobs(order_id,run_after)
                        SELECT id,clock_timestamp() FROM changed
                        ON CONFLICT(order_id) DO NOTHING
                    ), event AS (
                        INSERT INTO event_outbox(kind,order_id)
                        SELECT 'ORDER_READY',id FROM changed
                    )
                    SELECT * FROM changed
                    """, MAPPER, id);
            wakeAfterCommit();
            return changed;
        }
        OrderRecord changed = db.queryForObject("UPDATE orders SET status=?,updated_at=clock_timestamp() WHERE id=? RETURNING *",
                MAPPER, target.name(), id);
        if (target == OrderState.CANCELLED || target == OrderState.DELIVERED) wakeAfterCommit();
        return changed;
    }

    private void wakeAfterCommit() {
        if (idleWake != null) idleWake.afterCommit(); // direct DB test construction has no scheduler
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
        if (!order.status().equals("CANCELLED")) {
            // New event and payment mutation are one statement in this order-first
            // transaction. Only the successful unique event INSERT can mark it paid.
            Boolean inserted = db.queryForObject("""
                    WITH event AS (
                        INSERT INTO payment_events(event_id,order_id) VALUES(?,?)
                        ON CONFLICT(event_id) DO NOTHING RETURNING order_id
                    ), paid AS (
                        UPDATE orders SET paid=true,updated_at=clock_timestamp()
                        WHERE id IN (SELECT order_id FROM event) AND NOT paid
                    )
                    SELECT EXISTS(SELECT 1 FROM event)
                    """, Boolean.class, eventId, orderId);
            if (Boolean.TRUE.equals(inserted)) return new PaymentResult(orderId, false);
        }
        // A fresh statement sees any conflicting transaction's committed event.
        // Cancelled orders still allow a previously processed same-order replay,
        // but must not record a new event or change payment state.
        var existing = db.query("SELECT order_id FROM payment_events WHERE event_id=?",
                (rs,i)->rs.getObject("order_id",UUID.class), eventId);
        if (!existing.isEmpty()) {
            if (!orderId.equals(existing.getFirst())) throw ApiException.conflict("Event ID reused for different order");
            return new PaymentResult(orderId, true);
        }
        throw ApiException.conflict("Cannot pay a cancelled order");
    }

    public record PaymentResult(UUID orderId, boolean duplicate) {}
}
