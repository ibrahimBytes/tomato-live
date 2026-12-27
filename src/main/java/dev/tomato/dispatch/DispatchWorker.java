package dev.tomato.dispatch;

import jakarta.annotation.PreDestroy;
import dev.tomato.common.IdleWake;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Component
public class DispatchWorker {
    private static final Logger log=LoggerFactory.getLogger(DispatchWorker.class);
    private static final String STREAM="tomato:events";
    private final JdbcTemplate jdbc;
    @Autowired private IdleWake idleWake;
    private final StringRedisTemplate redis;
    private final DispatchService dispatch;
    private final ExecutorService workers=Executors.newFixedThreadPool(4);
    private final AtomicBoolean draining=new AtomicBoolean();
    private String cursor="0-0";
    private long retryRedisAfter;

    public DispatchWorker(JdbcTemplate jdbc,StringRedisTemplate redis,DispatchService dispatch) {
        this.jdbc=jdbc; this.redis=redis; this.dispatch=dispatch;
    }

    private record Event(long id,String kind,UUID orderId) {}

    /**
     * The DB transaction that makes an order ready persists both its durable job
     * and an outbox row. The stream acts as wake-up delivery, DB jobs as recovery.
     * A crash after XADD before marking published causes a harmless duplicate.
     */
    @Scheduled(fixedDelayString="${tomato.stream-interval-ms:500}")
    public void publishAndReadStream() {
        if (idleWake.idle(IdleWake.Lane.OUTBOX) || System.currentTimeMillis()<retryRedisAfter) return;
        long observedGeneration=idleWake.generation();
        boolean emptyOutbox=false;
        try {
            List<Event> events=jdbc.query("""
                SELECT id,kind,order_id FROM event_outbox WHERE published_at IS NULL ORDER BY id LIMIT 100
                """,(rs,n)->new Event(rs.getLong("id"),rs.getString("kind"),rs.getObject("order_id",UUID.class)));
            emptyOutbox=events.isEmpty();
            List<Long> published=new ArrayList<>();
            try {
                for (Event event:events) {
                    RecordId id=redis.opsForStream().add(STREAM,Map.of("id",Long.toString(event.id()),
                            "kind",event.kind(),"order_id",event.orderId().toString()));
                    if (id==null) break;
                    published.add(event.id());
                }
            } finally {
                // Mark only successful XADDs; crash before this UPDATE produces
                // duplicate wakeups, never lost jobs. One DB round trip per batch.
                if (!published.isEmpty()) {
                    String marks=String.join(",",Collections.nCopies(published.size(),"?"));
                    jdbc.update("UPDATE event_outbox SET published_at=clock_timestamp() WHERE published_at IS NULL AND id IN ("+marks+")",
                            published.toArray());
                }
            }
            List<MapRecord<String,Object,Object>> records=redis.opsForStream().read(
                    StreamReadOptions.empty().count(100), StreamOffset.create(STREAM,ReadOffset.from(cursor)));
            boolean wake=false;
            if (records!=null) for (var record:records) {
                if ("ORDER_READY".equals(String.valueOf(record.getValue().get("kind")))) wake=true;
                cursor=record.getId().getValue();
            }
            // Coalesce stream entries into one queue drain instead of repeating
            // the same GEO + SQL work for each duplicate/outdated message.
            if (wake) recoverDueJobs();
            // Jobs survive stream trimming, so bound the cache footprint.
            if (!events.isEmpty()) redis.opsForStream().trim(STREAM,10_000,true);
            if (emptyOutbox && (records==null || records.size()<100))
                idleWake.markIdle(IdleWake.Lane.OUTBOX,observedGeneration);
        } catch (RuntimeException ex) {
            retryRedisAfter=System.currentTimeMillis()+10_000;
            // A successful empty durable outbox remains empty even if volatile
            // stream reads fail; outstanding jobs have their own recovery gate.
            if (emptyOutbox) idleWake.markIdle(IdleWake.Lane.OUTBOX,observedGeneration);
            log.warn("Redis stream delayed; DB queue recovery remains active: {}",ex.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString="${tomato.dispatch-poll-ms:250}")
    public void recoverDueJobs() {
        if (idleWake.idle(IdleWake.Lane.JOBS) || !draining.compareAndSet(false,true)) return;
        try {
            long observedGeneration=idleWake.generation();
            // Bounded concurrency: multiple jobs can progress in parallel, while
            // PostgreSQL SKIP LOCKED protects against duplicate workers/streams.
            var due=dispatch.dueOrdersWithLocations(100);
            if (idleWake.enabled() && due.isEmpty() && !dispatch.hasOutstandingJobs()) {
                // An empty due result alone is not proof of empty queue:
                // future offer expirations must keep this scheduler active.
                idleWake.markIdle(IdleWake.Lane.JOBS,observedGeneration);
                return;
            }
            var tasks=due.stream()
                    .map(order -> CompletableFuture.runAsync(() -> runOne(order),workers))
                    .toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(tasks).join();
        } catch (RuntimeException ex) {
            log.warn("Dispatch polling failed; retrying: {}",ex.getClass().getSimpleName());
        } finally { draining.set(false); }
    }

    @PreDestroy
    public void shutdown() { workers.shutdownNow(); }

    private void runOne(DispatchService.DueOrder order) {
        try { dispatch.dispatchOne(order.id(),dispatch.nearbyHints(order)); }
        catch (RuntimeException ex) { log.warn("Dispatch job {} will retry: {}",order.id(),ex.getClass().getSimpleName()); }
    }
}
