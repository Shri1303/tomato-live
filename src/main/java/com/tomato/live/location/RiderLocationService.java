package com.tomato.live.location;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.common.config.TomatoProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.location.LocationDtos.LocationUpdateResponse;
import com.tomato.live.location.LocationDtos.NearbyRider;
import com.tomato.live.location.LocationDtos.RiderCoordinates;
import com.tomato.live.location.LocationEvents.RiderLocationUpdatedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class RiderLocationService {

    public record SeededRider(UUID riderId, double lat, double lng) {}

    public static final String GEO_KEY = "tomato:riders:geo";
    private static final String HEARTBEAT_PREFIX = "tomato:rider:heartbeat:";
    private static final String LOC_PREFIX = "tomato:rider:loc:";
    private static final String DB_SYNC_PREFIX = "tomato:rider:db-sync:";

    private final StringRedisTemplate redisTemplate;
    private final JdbcClient jdbcClient;
    private final ApplicationEventPublisher eventPublisher;
    private final long offlineThresholdSeconds;

    public RiderLocationService(
            StringRedisTemplate redisTemplate,
            JdbcClient jdbcClient,
            ApplicationEventPublisher eventPublisher,
            TomatoProperties properties
    ) {
        this.redisTemplate = redisTemplate;
        this.jdbcClient = jdbcClient;
        this.eventPublisher = eventPublisher;
        this.offlineThresholdSeconds = properties.rider().offlineThresholdSeconds();
    }

    public LocationUpdateResponse updateLocation(UUID riderId, double lat, double lng, CurrentActor actor) {
        if (!actor.isAdmin() && !actor.id().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "Riders can only update their own location");
        }

        Instant now = Instant.now();

        // Throttle PostgreSQL writes so 5s pings stay Redis-first while keeping ONLINE status accurate
        long dbSyncIntervalSeconds = Math.max(1L, Math.min(20L, offlineThresholdSeconds / 2));
        Boolean shouldSyncDb = redisTemplate.opsForValue()
                .setIfAbsent(dbSyncKey(riderId), "1", Duration.ofSeconds(dbSyncIntervalSeconds));

        if (Boolean.TRUE.equals(shouldSyncDb)) {
            int updated = jdbcClient.sql("""
                    UPDATE riders
                    SET status = 'ONLINE',
                        last_lat = :lat,
                        last_lng = :lng,
                        last_seen_at = :now,
                        updated_at = :now
                    WHERE id = :id
                    """)
                    .param("lat", lat)
                    .param("lng", lng)
                    .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .param("id", riderId)
                    .update();

            if (updated == 0) {
                redisTemplate.delete(dbSyncKey(riderId));
                throw ApiException.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId);
            }
        }

        // Pipeline GEOADD + heartbeat TTL + latest location hash + expire in a single Redis round-trip
        String member = riderId.toString();
        String hbKey = heartbeatKey(riderId);
        String lKey = locKey(riderId);
        Duration heartbeatTtl = Duration.ofSeconds(offlineThresholdSeconds);
        Duration locTtl = Duration.ofSeconds(Math.max(300L, offlineThresholdSeconds * 5));
        Map<String, String> locFields = Map.of(
                "lat", Double.toString(lat),
                "lng", Double.toString(lng),
                "updated_at", Long.toString(now.toEpochMilli())
        );

        redisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public Object execute(RedisOperations operations) throws DataAccessException {
                // Redis GEO uses (longitude, latitude) order
                operations.opsForGeo().add(GEO_KEY, new Point(lng, lat), member);
                operations.opsForValue().set(hbKey, "1", heartbeatTtl);
                operations.opsForHash().putAll(lKey, locFields);
                operations.expire(lKey, locTtl);
                return null;
            }
        });

        eventPublisher.publishEvent(new RiderLocationUpdatedEvent(riderId, lat, lng, now));
        return new LocationUpdateResponse(riderId, lat, lng, "ONLINE", now);
    }

    public void seedOnlineRiders(List<SeededRider> riders, Instant now) {
        if (riders == null || riders.isEmpty()) {
            return;
        }

        // 1. Single batch GEOADD (Point takes longitude, latitude)
        Map<String, Point> geoPoints = new LinkedHashMap<>(riders.size());
        for (SeededRider rider : riders) {
            geoPoints.put(rider.riderId().toString(), new Point(rider.lng(), rider.lat()));
        }
        redisTemplate.opsForGeo().add(GEO_KEY, geoPoints);

        // 2. Pipeline heartbeats, latest coordinates, and DB-sync throttle keys
        Duration heartbeatTtl = Duration.ofSeconds(offlineThresholdSeconds);
        Duration dbSyncTtl = Duration.ofSeconds(Math.max(1L, Math.min(20L, offlineThresholdSeconds / 2)));
        Duration locTtl = Duration.ofSeconds(Math.max(300L, offlineThresholdSeconds * 5));
        String nowMillis = Long.toString(now.toEpochMilli());

        redisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public Object execute(RedisOperations operations) throws DataAccessException {
                for (SeededRider rider : riders) {
                    UUID id = rider.riderId();
                    operations.opsForValue().set(heartbeatKey(id), "1", heartbeatTtl);
                    operations.opsForValue().set(dbSyncKey(id), "1", dbSyncTtl);

                    String locKey = locKey(id);
                    operations.opsForHash().putAll(locKey, Map.of(
                            "lat", Double.toString(rider.lat()),
                            "lng", Double.toString(rider.lng()),
                            "updated_at", nowMillis
                    ));
                    operations.expire(locKey, locTtl);
                }
                return null;
            }
        });
    }

    public List<NearbyRider> findNearbyOnlineRiders(double lat, double lng, double radiusKm, int limit) {
        GeoResults<GeoLocation<String>> results = redisTemplate.opsForGeo().search(
                GEO_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                GeoSearchCommandArgs.newGeoSearchArgs()
                        .includeDistance()
                        .sortAscending()
                        .limit(limit)
        );

        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<GeoLocation<String>>> entries = results.getContent();
        List<String> heartbeatKeys = entries.stream()
                .map(r -> HEARTBEAT_PREFIX + r.getContent().getName())
                .toList();

        List<String> heartbeats = redisTemplate.opsForValue().multiGet(heartbeatKeys);
        List<NearbyRider> onlineRiders = new ArrayList<>();
        List<String> staleMembers = new ArrayList<>();

        for (int i = 0; i < entries.size(); i++) {
            GeoResult<GeoLocation<String>> entry = entries.get(i);
            String member = entry.getContent().getName();
            boolean alive = heartbeats != null && i < heartbeats.size() && heartbeats.get(i) != null;

            if (alive) {
                double meters = entry.getDistance() != null
                        ? entry.getDistance().in(Metrics.KILOMETERS).getValue() * 1000.0
                        : 0.0;
                onlineRiders.add(new NearbyRider(UUID.fromString(member), meters));
            } else {
                staleMembers.add(member);
            }
        }

        if (!staleMembers.isEmpty()) {
            pruneOfflineRiders(staleMembers);
        }

        return onlineRiders;
    }

    public boolean isOnline(UUID riderId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(heartbeatKey(riderId)));
    }

    public Optional<RiderCoordinates> getLatestCoordinates(UUID riderId) {
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(locKey(riderId));
        if (!entries.isEmpty() && entries.containsKey("lat") && entries.containsKey("lng")) {
            double lat = Double.parseDouble(entries.get("lat").toString());
            double lng = Double.parseDouble(entries.get("lng").toString());
            long updatedMillis = Long.parseLong(entries.getOrDefault("updated_at", "0").toString());
            Instant updatedAt = updatedMillis > 0 ? Instant.ofEpochMilli(updatedMillis) : Instant.now();
            return Optional.of(new RiderCoordinates(lat, lng, updatedAt));
        }

        return jdbcClient.sql("""
                SELECT last_lat, last_lng, last_seen_at
                FROM riders
                WHERE id = :id AND last_lat IS NOT NULL AND last_lng IS NOT NULL
                """)
                .param("id", riderId)
                .query((rs, rowNum) -> {
                    OffsetDateTime seen = rs.getObject("last_seen_at", OffsetDateTime.class);
                    return new RiderCoordinates(
                            rs.getDouble("last_lat"),
                            rs.getDouble("last_lng"),
                            seen != null ? seen.toInstant() : Instant.now()
                    );
                })
                .optional();
    }

    public void sweepOfflineRiders() {
        List<UUID> dbOnlineRiders = jdbcClient.sql("SELECT id FROM riders WHERE status = 'ONLINE'")
                .query(UUID.class)
                .list();

        if (dbOnlineRiders.isEmpty()) {
            return;
        }

        List<String> keys = dbOnlineRiders.stream()
                .map(RiderLocationService::heartbeatKey)
                .toList();
        List<String> heartbeats = redisTemplate.opsForValue().multiGet(keys);

        List<String> offlineMembers = new ArrayList<>();
        for (int i = 0; i < dbOnlineRiders.size(); i++) {
            boolean alive = heartbeats != null && i < heartbeats.size() && heartbeats.get(i) != null;
            if (!alive) {
                offlineMembers.add(dbOnlineRiders.get(i).toString());
            }
        }

        if (!offlineMembers.isEmpty()) {
            pruneOfflineRiders(offlineMembers);
        }
    }

    private void pruneOfflineRiders(List<String> staleMembers) {
        redisTemplate.opsForGeo().remove(GEO_KEY, staleMembers.toArray(String[]::new));
        List<UUID> staleIds = staleMembers.stream().map(UUID::fromString).toList();
        jdbcClient.sql("""
                UPDATE riders
                SET status = 'OFFLINE',
                    updated_at = NOW()
                WHERE id IN (:ids) AND status = 'ONLINE'
                """)
                .param("ids", staleIds)
                .update();
        staleIds.forEach(id -> redisTemplate.delete(dbSyncKey(id)));
    }

    private static String heartbeatKey(UUID riderId) {
        return HEARTBEAT_PREFIX + riderId;
    }

    private static String locKey(UUID riderId) {
        return LOC_PREFIX + riderId;
    }

    private static String dbSyncKey(UUID riderId) {
        return DB_SYNC_PREFIX + riderId;
    }
}
