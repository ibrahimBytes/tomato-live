package dev.tomato.dispatch;

import dev.tomato.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoRadiusCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class RiderLocations {
    private static final Logger log = LoggerFactory.getLogger(RiderLocations.class);
    private static final String GEO_KEY = "tomato:riders:geo";
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final AtomicLong redisUnavailableUntil = new AtomicLong();

    public RiderLocations(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    public void update(UUID id, double lat, double lng) {
        if (!Double.isFinite(lat) || !Double.isFinite(lng) || lat < -90 || lat > 90 || lng < -180 || lng > 180)
            throw ApiException.badRequest("Invalid latitude or longitude");
        int count = jdbc.update("""
                UPDATE riders SET latitude=?, longitude=?, last_ping=clock_timestamp() WHERE id=?
                """, lat, lng, id);
        if (count == 0) throw ApiException.notFound("Rider not found");
        // Redis GEO supports latitudes within ±85.05112878; PostgreSQL remains authoritative.
        if (Math.abs(lat) <= 85.05112878 && redisAvailable()) {
            try {
                redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), id.toString());
            } catch (RuntimeException ex) { markRedisUnavailable(ex); }
        }
    }

    public List<UUID> nearby(double lat, double lng, double radiusKm) {
        if (Math.abs(lat) > 85.05112878 || !redisAvailable()) return List.of();
        try {
            var results = redis.opsForGeo().radius(GEO_KEY,
                    new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS)),
                    GeoRadiusCommandArgs.newGeoRadiusArgs().sortAscending());
            if (results == null) return List.of();
            List<UUID> ids = new ArrayList<>();
            results.forEach(result -> {
                try { ids.add(UUID.fromString(result.getContent().getName())); }
                catch (IllegalArgumentException ignored) { /* malformed cache entry */ }
            });
            return ids;
        } catch (RuntimeException ex) {
            markRedisUnavailable(ex);
            return List.of();
        }
    }

    private boolean redisAvailable() { return System.currentTimeMillis() >= redisUnavailableUntil.get(); }

    private void markRedisUnavailable(RuntimeException ex) {
        redisUnavailableUntil.set(System.currentTimeMillis() + 10_000);
        log.warn("Redis GEO unavailable, using PostgreSQL rider positions: {}", ex.getClass().getSimpleName());
    }
}
