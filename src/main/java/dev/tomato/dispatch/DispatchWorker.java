package dev.tomato.dispatch;

import jakarta.annotation.PreDestroy;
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
    private final StringRedisTemplate redis;
    private final DispatchService dispatch;
    private final ExecutorService workers=Executors.newFixedThreadPool(4);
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
        if (System.currentTimeMillis()<retryRedisAfter) return;
        try {
            List<Event> events=jdbc.query("""
                SELECT id,kind,order_id FROM event_outbox WHERE published_at IS NULL ORDER BY id LIMIT 100
                """,(rs,n)->new Event(rs.getLong("id"),rs.getString("kind"),rs.getObject("order_id",UUID.class)));
            for (Event event:events) {
                RecordId id=redis.opsForStream().add(STREAM,Map.of("id",Long.toString(event.id()),
                        "kind",event.kind(),"order_id",event.orderId().toString()));
                if (id==null) break;
                jdbc.update("UPDATE event_outbox SET published_at=clock_timestamp() WHERE id=? AND published_at IS NULL",event.id());
            }
            List<MapRecord<String,Object,Object>> records=redis.opsForStream().read(
                    StreamReadOptions.empty().count(100), StreamOffset.create(STREAM,ReadOffset.from(cursor)));
            if (records!=null) for (var record:records) {
                String kind=String.valueOf(record.getValue().get("kind"));
                if ("ORDER_READY".equals(kind)) runOne(UUID.fromString(String.valueOf(record.getValue().get("order_id"))));
                cursor=record.getId().getValue();
            }
            // Jobs survive stream trimming, so bound the cache footprint.
            if (!events.isEmpty()) redis.opsForStream().trim(STREAM,10_000,true);
        } catch (RuntimeException ex) {
            retryRedisAfter=System.currentTimeMillis()+10_000;
            log.warn("Redis stream delayed; DB queue recovery remains active: {}",ex.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString="${tomato.dispatch-poll-ms:250}")
    public void recoverDueJobs() {
        try {
            // Bounded concurrency: multiple jobs can progress in parallel, while
            // PostgreSQL SKIP LOCKED protects against duplicate workers/streams.
            var tasks=dispatch.dueOrders(100).stream()
                    .map(id -> CompletableFuture.runAsync(() -> runOne(id),workers))
                    .toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(tasks).join();
        } catch (RuntimeException ex) {
            log.warn("Dispatch polling failed; retrying: {}",ex.getClass().getSimpleName());
        }
    }

    @PreDestroy
    public void shutdown() { workers.shutdownNow(); }

    private void runOne(UUID id) {
        try { dispatch.dispatchOne(id,dispatch.nearbyHints(id)); }
        catch (RuntimeException ex) { log.warn("Dispatch job {} will retry: {}",id,ex.getClass().getSimpleName()); }
    }
}
