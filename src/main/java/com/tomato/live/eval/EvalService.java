package com.tomato.live.eval;

import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import com.tomato.live.eval.EvalDtos.CustomerActor;
import com.tomato.live.eval.EvalDtos.EvalActorsRequest;
import com.tomato.live.eval.EvalDtos.EvalActorsResponse;
import com.tomato.live.eval.EvalDtos.RestaurantActor;
import com.tomato.live.eval.EvalDtos.RiderActor;
import com.tomato.live.location.RiderLocationService;
import com.tomato.live.location.RiderLocationService.SeededRider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class EvalService {

    // Small ~500m jitter around the provided "near" coordinates
    private static final double JITTER_DEGREES = 0.005;

    private final JdbcClient jdbcClient;
    private final JwtService jwtService;
    private final RiderLocationService locationService;

    public EvalService(
            JdbcClient jdbcClient,
            JwtService jwtService,
            RiderLocationService locationService
    ) {
        this.jdbcClient = jdbcClient;
        this.jwtService = jwtService;
        this.locationService = locationService;
    }

    @Transactional
    public EvalActorsResponse createActors(EvalActorsRequest req) {
        List<RiderActor> riders = new ArrayList<>(req.riderCount());
        List<SeededRider> ridersToSeed = new ArrayList<>(req.riderCount());
        List<RestaurantActor> restaurants = new ArrayList<>(req.restaurantCount());
        List<CustomerActor> customers = new ArrayList<>(req.customerCount());

        int capacity = req.resolvedCapacity();
        double baseLat = req.baseLat();
        double baseLng = req.baseLng();
        Instant now = Instant.now();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        for (int i = 0; i < req.riderCount(); i++) {
            UUID id = UUID.randomUUID();
            double lat = clampLat(baseLat + randomJitter());
            double lng = clampLng(baseLng + randomJitter());

            insertUser(id, Role.RIDER, "Eval Rider " + (i + 1));
            jdbcClient.sql("""
                    INSERT INTO riders (id, capacity, active_order_count, status, last_lat, last_lng, last_seen_at)
                    VALUES (:id, :capacity, 0, 'ONLINE', :lat, :lng, :now)
                    """)
                    .param("id", id)
                    .param("capacity", capacity)
                    .param("lat", lat)
                    .param("lng", lng)
                    .param("now", nowUtc)
                    .update();

            ridersToSeed.add(new SeededRider(id, lat, lng));
            riders.add(new RiderActor(id, jwtService.issueToken(id, Role.RIDER), capacity));
        }

        for (int i = 0; i < req.restaurantCount(); i++) {
            UUID id = UUID.randomUUID();
            double lat = clampLat(baseLat + randomJitter());
            double lng = clampLng(baseLng + randomJitter());
            String name = "Eval Restaurant " + (i + 1);

            insertUser(id, Role.RESTAURANT, name);
            jdbcClient.sql("""
                    INSERT INTO restaurants (id, name, lat, lng)
                    VALUES (:id, :name, :lat, :lng)
                    """)
                    .param("id", id)
                    .param("name", name)
                    .param("lat", lat)
                    .param("lng", lng)
                    .update();

            restaurants.add(new RestaurantActor(id, jwtService.issueToken(id, Role.RESTAURANT)));
        }

        for (int i = 0; i < req.customerCount(); i++) {
            UUID id = UUID.randomUUID();
            insertUser(id, Role.CUSTOMER, "Eval Customer " + (i + 1));
            customers.add(new CustomerActor(id, jwtService.issueToken(id, Role.CUSTOMER)));
        }

        if (!ridersToSeed.isEmpty()) {
            seedInRedisAfterCommit(ridersToSeed, now);
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private void seedInRedisAfterCommit(List<SeededRider> ridersToSeed, Instant now) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    locationService.seedOnlineRiders(ridersToSeed, now);
                }
            });
        } else {
            locationService.seedOnlineRiders(ridersToSeed, now);
        }
    }

    private void insertUser(UUID id, Role role, String name) {
        jdbcClient.sql("""
                INSERT INTO users (id, role, name, email)
                VALUES (:id, :role, :name, :email)
                """)
                .param("id", id)
                .param("role", role.name())
                .param("name", name)
                .param("email", role.name().toLowerCase() + "-" + id + "@eval.tomato.live")
                .update();
    }

    private static double randomJitter() {
        return ThreadLocalRandom.current().nextDouble(-JITTER_DEGREES, JITTER_DEGREES);
    }

    private static double clampLat(double lat) {
        return Math.max(-90.0, Math.min(90.0, lat));
    }

    private static double clampLng(double lng) {
        return Math.max(-180.0, Math.min(180.0, lng));
    }
}
