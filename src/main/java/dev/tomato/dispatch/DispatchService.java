package dev.tomato.dispatch;

import dev.tomato.common.ApiException;
import dev.tomato.common.IdleWake;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class DispatchService {
    private final JdbcTemplate jdbc;
    @Autowired private IdleWake idleWake;
    private final RiderLocations locations;
    private final double radiusKm;

    public DispatchService(JdbcTemplate jdbc, RiderLocations locations,
                           @Value("${tomato.dispatch-radius-km:10}") double radiusKm) {
        this.jdbc = jdbc;
        this.locations = locations;
        this.radiusKm = radiusKm;
    }

    public record OfferSummary(UUID offer_id, UUID order_id) {}
    private record Order(UUID id, String status, UUID riderId, double lat, double lng) {}
    private record Candidate(UUID id, double distanceKm) {}
    private record Reservation(int capacity,int active,double latitude,double longitude) {}

    private record TimedOffer(OfferSummary summary, long deadlineNanos) {}
    private record OfferProjection(Map<UUID,List<TimedOffer>> byRider, long refreshedAtNanos) {}
    private volatile OfferProjection offerProjection = new OfferProjection(Map.of(), 0);
    private final java.util.concurrent.atomic.AtomicBoolean refreshingOffers = new java.util.concurrent.atomic.AtomicBoolean();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DispatchService.class);

    /**
     * One bounded, read-only query replaces per-rider polling queries. The
     * projection is only a discovery hint: acceptance still uses locked,
     * authoritative PostgreSQL rows and checks the database clock.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${tomato.offer-snapshot-ms:350}")
    public void refreshOfferProjection() {
        if (idleWake.idle(IdleWake.Lane.OFFERS) || !refreshingOffers.compareAndSet(false,true)) return;
        try {
        long observedGeneration=idleWake.generation();
        long started=System.nanoTime();
        var grouped=new java.util.HashMap<UUID,List<TimedOffer>>();
        jdbc.query("""
            SELECT f.rider_id,f.id,f.order_id,
                   EXTRACT(EPOCH FROM f.expires_at-clock_timestamp()) AS seconds_remaining
            FROM offers f JOIN orders o ON o.id=f.order_id
            WHERE f.status='PENDING' AND f.expires_at>clock_timestamp()
              AND o.status='READY' AND o.rider_id IS NULL
            ORDER BY f.expires_at,f.id
            """, rs -> {
                UUID rider=rs.getObject("rider_id",UUID.class);
                var summary=new OfferSummary(rs.getObject("id",UUID.class),rs.getObject("order_id",UUID.class));
                // Convert DB-clock expiry to a conservative monotonic deadline.
                // Using query start (not response time) cannot extend an offer
                // because of transport/pool waits or system clock skew.
                long remaining=(long)(rs.getDouble("seconds_remaining")*1_000_000_000L);
                if (remaining>0) grouped.computeIfAbsent(rider,k->new ArrayList<>()).add(
                    new TimedOffer(summary,started+remaining));
            });
        grouped.replaceAll((rider,offers)->List.copyOf(offers));
        offerProjection=new OfferProjection(Map.copyOf(grouped),started);
        if (grouped.isEmpty()) idleWake.markIdle(IdleWake.Lane.OFFERS,observedGeneration);
        } catch (org.springframework.dao.DataAccessException e) {
            LOG.warn("Offer projection temporarily stale: {}",e.getClass().getSimpleName());
        } finally { refreshingOffers.set(false); }
    }

    public List<OfferSummary> riderOffers(UUID riderId) {
        // Authentication already binds the requested ID to a signed rider token.
        // A briefly stale offer may be refused by accept(); expired offers are
        // filtered on read and the projection is never used to reserve capacity.
        var current=offerProjection;
        // Discovery must not borrow a DB connection from customer/order writes.
        // The scheduler refreshes this snapshot, including after transient DB failures.
        var offers=current.byRider().get(riderId);
        if (offers == null || offers.isEmpty()) return List.of();
        long now=System.nanoTime();
        return offers.stream().filter(o->o.deadlineNanos()-now>0).map(TimedOffer::summary).toList();
    }

    /** Atomic claim: every writer takes locks in order -> offers -> rider. */
    @Transactional
    public Map<String,Object> accept(UUID riderId, UUID offerId) {
        var orders = jdbc.query("""
                SELECT o.id,o.status,o.rider_id FROM orders o
                WHERE o.id=(SELECT order_id FROM offers WHERE id=? AND rider_id=?)
                FOR UPDATE OF o
                """, (rs,n) -> new Order(rs.getObject("id",UUID.class),rs.getString("status"),
                    rs.getObject("rider_id",UUID.class),0,0),offerId,riderId);
        if (orders.isEmpty()) throw ApiException.notFound("Offer not found");
        Order order = orders.getFirst();
        UUID orderId = order.id();
        var offers = jdbc.query("""
                SELECT status, expires_at > clock_timestamp() AS valid
                FROM offers WHERE id=? AND order_id=? AND rider_id=? FOR UPDATE
                """, (rs,n) -> new Object[]{rs.getString("status"),rs.getBoolean("valid")}, offerId,orderId,riderId);
        if (offers.isEmpty()) throw ApiException.notFound("Offer not found");
        Object[] offer = offers.getFirst();
        // Retried acceptance is safe: do not increment capacity again.
        if ("ACCEPTED".equals(offer[0]) && riderId.equals(order.riderId()))
            return accepted(offerId,orderId,riderId);
        if (!"READY".equals(order.status()) || order.riderId()!=null ||
                !"PENDING".equals(offer[0]) || !Boolean.TRUE.equals(offer[1]))
            throw ApiException.conflict("Offer expired or no longer available");
        // Lock and increment only if still online and below capacity; DB CHECK protects the invariant.
        int reserved = jdbc.update("""
                UPDATE riders SET active_count=active_count+1
                WHERE id=? AND active_count<capacity AND last_ping>clock_timestamp()-interval '60 seconds'
                """, riderId);
        if (reserved != 1) throw ApiException.conflict("Rider is offline or at capacity");
        // Re-check expiry after potentially waiting for the rider's row lock.
        // All business rows are already locked. Data-modifying CTEs execute only
        // when the previous RETURNING row exists; a failed claim rolls back capacity.
        int assigned = jdbc.queryForObject("""
                WITH claimed AS (
                    UPDATE offers SET status='ACCEPTED'
                    WHERE id=? AND status='PENDING' AND expires_at>clock_timestamp()
                    RETURNING order_id
                ), assigned AS (
                    UPDATE orders SET rider_id=?,updated_at=clock_timestamp()
                    WHERE id=(SELECT order_id FROM claimed)
                      AND status='READY' AND rider_id IS NULL
                    RETURNING id
                ), removed AS (
                    DELETE FROM dispatch_jobs WHERE order_id IN (SELECT id FROM assigned)
                ), emitted AS (
                    INSERT INTO event_outbox(kind,order_id)
                    SELECT 'RIDER_ASSIGNED',id FROM assigned
                )
                SELECT count(*) FROM assigned
                """, Integer.class,offerId,riderId);
        if (assigned != 1) throw ApiException.conflict("Offer expired or order already assigned");
        idleWake.afterCommit();
        return accepted(offerId,orderId,riderId);
    }

    private Map<String,Object> accepted(UUID offerId, UUID orderId, UUID riderId) {
        return Map.of("offer_id",offerId,"order_id",orderId,"rider_id",riderId,"status","ACCEPTED");
    }

    public List<UUID> dueOrders(int limit) {
        return jdbc.query("""
                SELECT order_id FROM dispatch_jobs WHERE run_after<=clock_timestamp()
                ORDER BY run_after,order_id LIMIT ?
                """,(rs,n)->rs.getObject(1,UUID.class),limit);
    }

    public record DueOrder(UUID id,double lat,double lng) {}
    /** Batch snapshot; the transactional dispatch path always rechecks due/state. */
    public List<DueOrder> dueOrdersWithLocations(int limit) {
        return jdbc.query("""
                SELECT o.id,o.pickup_lat,o.pickup_lng FROM dispatch_jobs j
                JOIN orders o ON o.id=j.order_id
                WHERE j.run_after<=clock_timestamp() ORDER BY j.run_after,j.order_id LIMIT ?
                """,(rs,n)->new DueOrder(rs.getObject("id",UUID.class),
                  rs.getDouble("pickup_lat"),rs.getDouble("pickup_lng")),limit);
    }

    public boolean hasOutstandingJobs() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM dispatch_jobs)",Boolean.class));
    }

    public List<UUID> nearbyHints(DueOrder order) {
        return locations.nearby(order.lat(),order.lng(),radiusKm);
    }

    /** Read hints before taking the order lock; Redis failure cannot hold a business lock. */
    public List<UUID> nearbyHints(UUID id) {
        var coords=jdbc.query("SELECT pickup_lat,pickup_lng FROM orders o JOIN dispatch_jobs j ON j.order_id=o.id WHERE o.id=? AND j.run_after<=clock_timestamp()",
                (rs,n)->new double[]{rs.getDouble("pickup_lat"),rs.getDouble("pickup_lng")},id);
        if (coords.isEmpty()) return List.of();
        return locations.nearby(coords.getFirst()[0],coords.getFirst()[1],radiusKm);
    }

    /** Direct DB-only path for deterministic invocation and tests. */
    @Transactional
    public void dispatchOne(UUID id) { dispatchOne(id,List.of()); }

    /** One transaction for one job; retries safe after crashes and duplicate stream events. */
    @Transactional
    public void dispatchOne(UUID id,List<UUID> geoIds) {
        // Never lock queue first: order transitions and accept() also lock order first.
        var rows = jdbc.query("""
                SELECT id,status,rider_id,pickup_lat,pickup_lng FROM orders
                WHERE id=? FOR UPDATE SKIP LOCKED
                """, (rs,n)->new Order(rs.getObject("id",UUID.class),rs.getString("status"),
                        rs.getObject("rider_id",UUID.class),rs.getDouble("pickup_lat"),rs.getDouble("pickup_lng")),id);
        if (rows.isEmpty()) return;
        Order order=rows.getFirst();
        var jobs=jdbc.query("""
                SELECT run_after<=clock_timestamp() AS due FROM dispatch_jobs WHERE order_id=? FOR UPDATE
                """,(rs,n)->rs.getBoolean("due"),id);
        if (jobs.isEmpty() || !jobs.getFirst()) return;
        if (!"READY".equals(order.status()) || order.riderId()!=null) {
            jdbc.update("UPDATE offers SET status='CANCELLED' WHERE order_id=? AND status='PENDING'",id);
            jdbc.update("DELETE FROM dispatch_jobs WHERE order_id=?",id);
            return;
        }
        jdbc.update("""
                UPDATE offers SET status='EXPIRED'
                WHERE order_id=? AND status='PENDING' AND expires_at<=clock_timestamp()
                """,id);
        var pending=jdbc.query("SELECT expires_at FROM offers WHERE order_id=? AND status='PENDING' FOR UPDATE",
                (rs,n)->rs.getTimestamp(1),id);
        if (!pending.isEmpty()) {
            jdbc.update("UPDATE dispatch_jobs SET run_after=? WHERE order_id=?",pending.getFirst(),id);
            return;
        }
        var tried=jdbc.query("""
                SELECT rider_id,max(expires_at) AS last_offer FROM offers
                WHERE order_id=? AND status IN ('CANCELLED','EXPIRED') GROUP BY rider_id
                """,(rs,n)->Map.entry(rs.getObject("rider_id",UUID.class),rs.getTimestamp("last_offer").toInstant()),id);
        var lastOffer=new java.util.HashMap<UUID,Instant>();
        tried.forEach(e -> lastOffer.put(e.getKey(),e.getValue()));
        // Redis GEO is the normal spatial candidate lookup; PostgreSQL reconciles missed
        // members (initial evaluation seeds, interrupted writes, stale Redis entries).
        var candidates = nearest(order,geoIds);
        var eligible = new ArrayList<Candidate>();
        var cached = new HashSet<>(geoIds);
        for (var candidate : candidates) if (!lastOffer.containsKey(candidate.id())) eligible.add(candidate);
        if (eligible.isEmpty()) {
            // The current nearby pool has already been tried. Rotate through it by
            // oldest expiration, but give each rider a short cooldown before re-offering.
            Instant cutoff=Instant.now().minusSeconds(5);
            for (var c:candidates) if (lastOffer.get(c.id()).isBefore(cutoff)) eligible.add(c);
            eligible.sort(java.util.Comparator.comparing((Candidate c)->lastOffer.get(c.id()))
                    .thenComparingDouble(Candidate::distanceKm).thenComparing(Candidate::id));
        } else {
            // Distance order authoritative; GEO membership only breaks an exact tie.
            eligible.sort(java.util.Comparator.comparingDouble(Candidate::distanceKm)
                .thenComparing(c -> !cached.contains(c.id())).thenComparing(Candidate::id));
        }
        if (eligible.isEmpty()) { reschedule(id,5); return; }
        for (Candidate c : eligible) {
            // SKIP LOCKED means no deadlock even if other jobs rank riders in a different order.
            var available=jdbc.query("""
                SELECT capacity,active_count,latitude,longitude FROM riders
                WHERE id=? AND last_ping>clock_timestamp()-interval '60 seconds'
                AND active_count<capacity FOR UPDATE SKIP LOCKED
                """,(rs,n)->new Reservation(rs.getInt("capacity"),rs.getInt("active_count"),
                        rs.getDouble("latitude"),rs.getDouble("longitude")),c.id());
            if (available.isEmpty()) continue;
            Reservation cap=available.getFirst();
            if (distanceKm(order.lat(),order.lng(),cap.latitude(),cap.longitude())>radiusKm) continue;
            Integer reserved=jdbc.queryForObject("""
                    SELECT count(*) FROM offers WHERE rider_id=? AND status='PENDING'
                    AND expires_at>clock_timestamp()
                    """,Integer.class,c.id());
            // Pending offers are soft capacity reservations. All insertions serialize on rider row.
            if (cap.active()+reserved>=cap.capacity()) continue;
            UUID offerId=UUID.randomUUID();
            jdbc.update("""
                    WITH offered AS (
                        INSERT INTO offers(id,order_id,rider_id,expires_at,status)
                        VALUES (?,?,?,clock_timestamp()+interval '30 seconds','PENDING')
                        RETURNING order_id,expires_at
                    ), rescheduled AS (
                        UPDATE dispatch_jobs j SET run_after=offered.expires_at
                        FROM offered WHERE j.order_id=offered.order_id
                    )
                    INSERT INTO event_outbox(kind,order_id)
                    SELECT 'OFFER_CREATED',order_id FROM offered
                    """,offerId,id,c.id());
            idleWake.afterCommit();
            return;
        }
        reschedule(id,1);
    }

    private void reschedule(UUID id,int seconds) {
        jdbc.update("UPDATE dispatch_jobs SET run_after=clock_timestamp()+(? * interval '1 second') WHERE order_id=?",
                seconds,id);
    }

    private static double distanceKm(double lat1,double lng1,double lat2,double lng2) {
        double phi1=Math.toRadians(lat1),phi2=Math.toRadians(lat2);
        double c=Math.sin(phi1)*Math.sin(phi2)+Math.cos(phi1)*Math.cos(phi2)
                *Math.cos(Math.toRadians(lng2-lng1));
        return 6371.0088*Math.acos(Math.max(-1,Math.min(1,c)));
    }

    private List<Candidate> nearest(Order o,List<UUID> geoIds) {
        // Authoritative spherical distance in kilometres. Online and available checks are
        // repeated under each selected rider's row lock before making an offer.
        // A small GEO result is looked up by primary key first. Old positions and
        // newly seeded riders are reconciled from the online DB subset. This prevents
        // a crash between DB commit and Redis GEOADD from silently dropping a rider.
        if (geoIds.isEmpty()) return queryNearby(o,"",List.of());
        String marks=String.join(",",java.util.Collections.nCopies(geoIds.size(),"?"));
        var result=new ArrayList<>(queryNearby(o," AND id IN ("+marks+")",geoIds));
        result.addAll(queryNearby(o," AND id NOT IN ("+marks+")",geoIds));
        return result;
    }

    private List<Candidate> queryNearby(Order o,String filter,List<UUID> ids) {
        // Conservative bounding box makes the fallback spatial search indexable.
        // Longitude is unrestricted near poles, and wraps around ±180 degrees.
        double deltaLat=radiusKm/110.0;
        double minLat=Math.max(-90,o.lat()-deltaLat), maxLat=Math.min(90,o.lat()+deltaLat);
        double maxAbsLat=Math.max(Math.abs(minLat),Math.abs(maxLat));
        double deltaLng=maxAbsLat>=89.99?180:Math.min(180,radiusKm/(110.0*Math.cos(Math.toRadians(maxAbsLat))));
        var args=new ArrayList<Object>();
        args.add(o.lat()); args.add(o.lat()); args.add(o.lng());
        args.add(minLat); args.add(maxLat);
        String longitudeFilter="";
        if(deltaLng<180) {
            double low=o.lng()-deltaLng,high=o.lng()+deltaLng;
            if(low< -180) { longitudeFilter=" AND (longitude>=? OR longitude<=?)"; args.add(low+360);args.add(high); }
            else if(high>180) { longitudeFilter=" AND (longitude>=? OR longitude<=?)";args.add(low);args.add(high-360); }
            else {longitudeFilter=" AND longitude BETWEEN ? AND ?";args.add(low);args.add(high);}
        }
        args.addAll(ids); args.add(radiusKm);
        return jdbc.query("""
                SELECT id,km FROM (
                  SELECT id, 6371.0088*acos(least(1.0,greatest(-1.0,
                    sin(radians(?))*sin(radians(latitude)) +
                    cos(radians(?))*cos(radians(latitude))*cos(radians(longitude-?)))))
                    AS km
                  FROM riders
                  WHERE last_ping>clock_timestamp()-interval '60 seconds'
                    AND active_count<capacity AND latitude IS NOT NULL AND longitude IS NOT NULL
                    AND active_count + (SELECT count(*) FROM offers f
                        WHERE f.rider_id=riders.id AND f.status='PENDING'
                          AND f.expires_at>clock_timestamp()) < capacity
                    AND latitude BETWEEN ? AND ?
                """+longitudeFilter+filter+"""
                ) distances WHERE km<=? ORDER BY km,id
                """,(rs,n)->new Candidate(rs.getObject("id",UUID.class),rs.getDouble("km")),args.toArray());
    }
}
