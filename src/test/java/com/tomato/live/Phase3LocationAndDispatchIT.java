package com.tomato.live;

import com.tomato.live.location.RiderLocationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@TestPropertySource(properties = {
        "tomato.eval.hooks-enabled=true",
        "tomato.payment.webhook-secret=whsec_aiopen_r2_test",
        "tomato.dispatch.offer-ttl-seconds=2",
        "tomato.dispatch.sweeper-interval-ms=250",
        "tomato.rider.offline-threshold-seconds=2"
})
class Phase3LocationAndDispatchIT {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RiderLocationService locationService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void silentRiderGoesOfflineAfterHeartbeatThreshold() throws Exception {
        JsonNode actors = createActors(1, 0, 0, 19.2000, 72.9000, 2);
        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();

        pingLocation(riderId, riderToken, 19.2000, 72.9000);
        assertThat(locationService.isOnline(UUID.fromString(riderId))).isTrue();

        // Wait past offline-threshold-seconds (2s) + sweeper cycle
        Thread.sleep(2600);

        assertThat(locationService.isOnline(UUID.fromString(riderId))).isFalse();
        assertThat(locationService.findNearbyOnlineRiders(19.2000, 72.9000, 5.0, 10))
                .noneMatch(r -> r.riderId().toString().equals(riderId));

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM riders WHERE id = ?::uuid", String.class, riderId);
        assertThat(dbStatus).isEqualTo("OFFLINE");
    }

    @Test
    void nearestRiderOfferedFirstThenTimeoutRedispatchesAndRejectsLateAccept() throws Exception {
        // Isolated coordinates so other tests' riders don't interfere
        double baseLat = 18.5204;
        double baseLng = 73.8567;
        JsonNode actors = createActors(2, 1, 1, baseLat, baseLng, 2);

        String nearRiderId = actors.get("riders").get(0).get("id").asText();
        String nearRiderToken = actors.get("riders").get(0).get("token").asText();
        String farRiderId = actors.get("riders").get(1).get("id").asText();
        String farRiderToken = actors.get("riders").get(1).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String restaurantToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();

        // Pin exact restaurant coordinates so nearRider is clearly closer than farRider
        jdbcTemplate.update("UPDATE restaurants SET lat = ?, lng = ? WHERE id = ?::uuid",
                baseLat, baseLng, restaurantId);

        pingLocation(nearRiderId, nearRiderToken, baseLat + 0.0005, baseLng); // ~55m away
        pingLocation(farRiderId, farRiderToken, baseLat + 0.0080, baseLng);   // ~890m away

        String orderId = createPaidAcceptedReadyOrder(customerToken, restaurantId, restaurantToken, baseLat, baseLng);

        // 1. Nearest rider receives the offer asynchronously
        JsonNode nearOffer = waitForOffer(nearRiderId, nearRiderToken, orderId, Duration.ofSeconds(4));
        String expiredOfferId = nearOffer.get("offer_id").asText();

        // Keep farRider online while nearRider lets the 2s offer time out
        Thread.sleep(1100);
        pingLocation(nearRiderId, nearRiderToken, baseLat + 0.0005, baseLng);
        pingLocation(farRiderId, farRiderToken, baseLat + 0.0080, baseLng);

        // 2. Wait for timeout + re-dispatch to farRider
        JsonNode farOffer = waitForOffer(farRiderId, farRiderToken, orderId, Duration.ofSeconds(4));
        String farOfferId = farOffer.get("offer_id").asText();

        // 3. Late accept by nearRider must be rejected with 409 OFFER_EXPIRED
        mockMvc.perform(post("/api/riders/" + nearRiderId + "/offers/" + expiredOfferId + "/accept")
                        .header("Authorization", "Bearer " + nearRiderToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_EXPIRED"));

        // 4. farRider accepts -> succeeds and assigns order
        mockMvc.perform(post("/api/riders/" + farRiderId + "/offers/" + farOfferId + "/accept")
                        .header("Authorization", "Bearer " + farRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.rider_id").value(farRiderId));

        String assignedRider = jdbcTemplate.queryForObject(
                "SELECT rider_id::text FROM orders WHERE id = ?::uuid", String.class, orderId);
        assertThat(assignedRider).isEqualTo(farRiderId);
    }

    @Test
    void g1ConcurrentAcceptRaceOnCapacityOneRiderAllowsExactlyOneWinner() throws Exception {
        double baseLat = 12.9716;
        double baseLng = 77.5946;
        JsonNode actors = createActors(1, 1, 1, baseLat, baseLng, 1);

        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String restaurantToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();

        // Take pre-seeded rider offline in Redis GEO so worker doesn't auto-create offers before manual seeding
        redisTemplate.delete("tomato:rider:heartbeat:" + riderId);
        redisTemplate.opsForGeo().remove(RiderLocationService.GEO_KEY, riderId);

        // Create two READY orders (rider offline so worker doesn't auto-offer yet)
        String order1 = createPaidAcceptedReadyOrder(customerToken, restaurantId, restaurantToken, baseLat, baseLng);
        String order2 = createPaidAcceptedReadyOrder(customerToken, restaurantId, restaurantToken, baseLat, baseLng);

        // Directly seed two active PENDING offers for the same capacity=1 rider to force a tight lock race
        UUID offer1 = UUID.randomUUID();
        UUID offer2 = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO dispatch_offers (id, order_id, rider_id, status, attempt_number, distance_meters, expires_at)
                VALUES (?::uuid, ?::uuid, ?::uuid, 'PENDING', 1, 100.0, NOW() + INTERVAL '30 seconds')
                """, offer1.toString(), order1, riderId);
        jdbcTemplate.update("""
                INSERT INTO dispatch_offers (id, order_id, rider_id, status, attempt_number, distance_meters, expires_at)
                VALUES (?::uuid, ?::uuid, ?::uuid, 'PENDING', 1, 120.0, NOW() + INTERVAL '30 seconds')
                """, offer2.toString(), order2, riderId);

        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer1 + "/accept")
                                .header("Authorization", "Bearer " + riderToken))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> f2 = pool.submit(() -> {
                gate.await();
                return mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer2 + "/accept")
                                .header("Authorization", "Bearer " + riderToken))
                        .andReturn().getResponse().getStatus();
            });

            gate.countDown();
            List<Integer> statuses = List.of(f1.get(), f2.get());

            assertThat(statuses).containsExactlyInAnyOrder(200, 409);

            Integer activeCount = jdbcTemplate.queryForObject(
                    "SELECT active_order_count FROM riders WHERE id = ?::uuid", Integer.class, riderId);
            assertThat(activeCount).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void g1ParallelDispatchStressTestZeroDoubleAssignmentAndZeroOverCapacity() throws Exception {
        double baseLat = 28.6139;
        double baseLng = 77.2090;
        int riderCount = 5;
        int capacity = 2;
        int totalOrders = 14; // > 10 total slots (5 * 2) to verify capacity saturation too

        JsonNode actors = createActors(riderCount, 2, 1, baseLat, baseLng, capacity);
        String customerToken = actors.get("customers").get(0).get("token").asText();

        List<String> riderIds = new ArrayList<>();
        List<String> riderTokens = new ArrayList<>();
        for (int i = 0; i < riderCount; i++) {
            String rid = actors.get("riders").get(i).get("id").asText();
            String rtok = actors.get("riders").get(i).get("token").asText();
            riderIds.add(rid);
            riderTokens.add(rtok);
            pingLocation(rid, rtok, baseLat + (i * 0.0004), baseLng);
        }

        // Create and mark 14 orders READY concurrently across 2 restaurants
        ExecutorService orderPool = Executors.newFixedThreadPool(8);
        List<String> orderIds;
        try {
            List<Callable<String>> orderTasks = new ArrayList<>();
            for (int i = 0; i < totalOrders; i++) {
                JsonNode rest = actors.get("restaurants").get(i % 2);
                String restId = rest.get("id").asText();
                String restToken = rest.get("token").asText();
                orderTasks.add(() -> createPaidAcceptedReadyOrder(customerToken, restId, restToken, baseLat, baseLng));
            }
            orderIds = new ArrayList<>();
            for (Future<String> future : orderPool.invokeAll(orderTasks)) {
                orderIds.add(future.get());
            }
        } finally {
            orderPool.shutdownNow();
        }

        // 5 rider loops concurrently poll offers and fire 3 racing accept requests per offer
        AtomicInteger acceptedCount = new AtomicInteger(0);
        ExecutorService riderPool = Executors.newVirtualThreadPerTaskExecutor();
        long deadline = System.currentTimeMillis() + 10_000;
        try {
            List<Future<?>> loops = new ArrayList<>();
            for (int i = 0; i < riderCount; i++) {
                final String rid = riderIds.get(i);
                final String rtok = riderTokens.get(i);
                final double rLat = baseLat + (i * 0.0004);
                loops.add(riderPool.submit(() -> {
                    while (System.currentTimeMillis() < deadline && acceptedCount.get() < riderCount * capacity) {
                        try {
                            pingLocation(rid, rtok, rLat, baseLng);
                            MvcResult res = mockMvc.perform(get("/api/riders/" + rid + "/offers")
                                            .header("Authorization", "Bearer " + rtok))
                                    .andExpect(status().isOk())
                                    .andReturn();
                            JsonNode offers = objectMapper.readTree(res.getResponse().getContentAsString()).get("offers");
                            for (JsonNode offer : offers) {
                                String offerId = offer.get("offer_id").asText();
                                // Fire 3 parallel accept calls for the same offer to hammer acceptance locks
                                try (ExecutorService racers = Executors.newVirtualThreadPerTaskExecutor()) {
                                    List<Future<Integer>> raceResults = new ArrayList<>();
                                    for (int r = 0; r < 3; r++) {
                                        raceResults.add(racers.submit(() -> mockMvc.perform(
                                                        post("/api/riders/" + rid + "/offers/" + offerId + "/accept")
                                                                .header("Authorization", "Bearer " + rtok))
                                                .andReturn().getResponse().getStatus()));
                                    }
                                    for (Future<Integer> rr : raceResults) {
                                        if (rr.get() == 200) {
                                            acceptedCount.incrementAndGet();
                                        }
                                    }
                                }
                            }
                            Thread.sleep(120);
                        } catch (Exception ignored) {
                            break;
                        }
                    }
                }));
            }
            for (Future<?> loop : loops) {
                loop.get();
            }
        } finally {
            riderPool.shutdownNow();
        }

        // Verify all 10 available slots were filled cleanly
        assertThat(acceptedCount.get()).isEqualTo(riderCount * capacity);

        // Invariant 1: ZERO double-assigned orders
        List<UUID> doubleAssigned = jdbcTemplate.queryForList("""
                SELECT order_id
                FROM dispatch_offers
                WHERE status = 'ACCEPTED'
                GROUP BY order_id
                HAVING COUNT(*) > 1
                """, UUID.class);
        assertThat(doubleAssigned).isEmpty();

        // Invariant 2: ZERO riders exceeding capacity
        Integer overCapacity = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE active_order_count > capacity", Integer.class);
        assertThat(overCapacity).isEqualTo(0);

        // Invariant 3: riders.active_order_count matches actual assigned orders in orders table
        for (String rid : riderIds) {
            Integer dbActive = jdbcTemplate.queryForObject(
                    "SELECT active_order_count FROM riders WHERE id = ?::uuid", Integer.class, rid);
            Integer assignedOrders = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM orders WHERE rider_id = ?::uuid", Integer.class, rid);
            assertThat(dbActive).isEqualTo(assignedOrders);
            assertThat(dbActive).isLessThanOrEqualTo(capacity);
        }

        // Invariant 4: assigned orders among our 14 match exactly 10
        String placeholders = String.join(",", orderIds.stream().map(id -> "'" + id + "'::uuid").toList());
        Integer totalAssigned = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE rider_id IS NOT NULL AND id IN (" + placeholders + ")",
                Integer.class);
        assertThat(totalAssigned).isEqualTo(riderCount * capacity);
    }

    private JsonNode waitForOffer(String riderId, String riderToken, String expectedOrderId, Duration timeout) throws Exception {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                            .header("Authorization", "Bearer " + riderToken))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode offers = objectMapper.readTree(res.getResponse().getContentAsString()).get("offers");
            for (JsonNode offer : offers) {
                if (expectedOrderId.equals(offer.get("order_id").asText())) {
                    return offer;
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for offer on order " + expectedOrderId + " for rider " + riderId);
    }

    private void pingLocation(String riderId, String riderToken, double lat, double lng) throws Exception {
        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": " + lat + ", \"lng\": " + lng + "}"))
                .andExpect(status().isOk());
    }

    private String createPaidAcceptedReadyOrder(
            String customerToken,
            String restaurantId,
            String restaurantToken,
            double lat,
            double lng
    ) throws Exception {
        String createBody = """
                {
                  "restaurant_id": "%s",
                  "total": 18.50,
                  "delivery_lat": %s,
                  "delivery_lng": %s
                }
                """.formatted(restaurantId, lat + 0.01, lng + 0.01);

        MvcResult created = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "p3-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();

        String orderId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asText();

        String webhookBody = """
                {
                  "id": "evt_%s",
                  "type": "payment.succeeded",
                  "data": {
                    "order_id": "%s",
                    "amount": 18.50
                  }
                }
                """.formatted(UUID.randomUUID(), orderId);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(webhookBody, Instant.now().getEpochSecond()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"READY\"}"))
                .andExpect(status().isOk());

        return orderId;
    }

    private JsonNode createActors(int riders, int restaurants, int customers, double lat, double lng, int capacity) throws Exception {
        String payload = """
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "near": {"lat": %s, "lng": %s},
                  "rider_capacity": %d
                }
                """.formatted(riders, restaurants, customers, lat, lng, capacity);

        MvcResult res = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private static String sign(String body, long timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }
}
