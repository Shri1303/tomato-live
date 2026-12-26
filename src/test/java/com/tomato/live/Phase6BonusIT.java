package com.tomato.live;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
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
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@TestPropertySource(properties = {
        "tomato.eval.hooks-enabled=true",
        "tomato.payment.webhook-secret=whsec_aiopen_r2_test",
        "tomato.dispatch.sweeper-interval-ms=250",
        "tomato.rate-limit.enabled=true",
        "tomato.rate-limit.window-seconds=60",
        "tomato.rate-limit.support-limit=3",
        "tomato.batching.enabled=true",
        "spring.ai.openai.api-key=not-configured"
})
class Phase6BonusIT {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void redisLuaSlidingWindowRateLimiterEnforcesLimitAndReturns429() throws Exception {
        JsonNode actors = createActors(0, 1, 1, 22.5726, 88.3639, 2);
        String customerToken = actors.get("customers").get(0).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String orderId = createOrder(customerToken, restaurantId, 22.5800, 88.3639);

        String askPayload = """
                {"order_id": "%s", "question": "Where is my order?"}
                """.formatted(orderId);

        // First 3 requests succeed with decreasing X-RateLimit-Remaining
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", "Bearer " + customerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(askPayload))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-RateLimit-Limit", "3"))
                    .andExpect(header().exists("X-RateLimit-Remaining"));
        }

        // 4th request within the same 60s window rejected with 429 ProblemDetail + Retry-After
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(askPayload))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void routeCompatibleRiderGetsBatchedWhileOppositeRouteYieldsToIdleRider() throws Exception {
        double restLat = 17.3850;
        double restLng = 78.4867;
        JsonNode actors = createActors(2, 1, 1, restLat, restLng, 2);

        String batchRiderId = actors.get("riders").get(0).get("id").asText();
        String batchRiderToken = actors.get("riders").get(0).get("token").asText();
        String idleRiderId = actors.get("riders").get(1).get("id").asText();
        String idleRiderToken = actors.get("riders").get(1).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String restaurantToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();

        jdbcTemplate.update("UPDATE restaurants SET lat = ?, lng = ? WHERE id = ?::uuid",
                restLat, restLng, restaurantId);

        // Seed Order 1 already assigned to batchRider heading NORTH (+0.010 lat)
        String order1 = createPaidAcceptedReadyOrder(
                customerToken, restaurantId, restaurantToken, restLat + 0.0100, restLng);
        jdbcTemplate.update("UPDATE orders SET rider_id = ?::uuid, status = 'PICKED_UP' WHERE id = ?::uuid",
                batchRiderId, order1);
        jdbcTemplate.update("DELETE FROM dispatch_offers WHERE order_id = ?::uuid", order1);
        jdbcTemplate.update("UPDATE riders SET active_order_count = 1 WHERE id = ?::uuid", batchRiderId);

        // Place batchRider ~390m away and idleRider ~550m away from restaurant
        pingLocation(batchRiderId, batchRiderToken, restLat + 0.0035, restLng);
        pingLocation(idleRiderId, idleRiderToken, restLat + 0.0050, restLng);

        // Order 2 goes to same neighborhood (+0.0110 lat, ~110m from Order 1 dropoff) -> batches onto batchRider
        String order2 = createPaidAcceptedReadyOrder(
                customerToken, restaurantId, restaurantToken, restLat + 0.0110, restLng);

        String batchOfferId = waitForOfferId(batchRiderId, batchRiderToken, order2, Duration.ofSeconds(4));
        mockMvc.perform(post("/api/riders/" + batchRiderId + "/offers/" + batchOfferId + "/accept")
                        .header("Authorization", "Bearer " + batchRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rider_id").value(batchRiderId));

        // Verify batchRider now carries 2 orders and metrics report at least 1 batched rider
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT active_order_count FROM riders WHERE id = ?::uuid", Integer.class, batchRiderId);
        assertThat(activeCount).isEqualTo(2);

        mockMvc.perform(get("/api/dispatch/metrics")
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active_batched_riders").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.surge_level").isNotEmpty());

        // Free 1 slot on batchRider, then send Order 3 heading SOUTH (-0.0250 lat, ~3.9km away) -> idleRider wins
        jdbcTemplate.update("UPDATE orders SET status = 'DELIVERED' WHERE id = ?::uuid", order2);
        jdbcTemplate.update("UPDATE riders SET active_order_count = 1 WHERE id = ?::uuid", batchRiderId);

        String order3 = createPaidAcceptedReadyOrder(
                customerToken, restaurantId, restaurantToken, restLat - 0.0250, restLng);

        String idleOfferId = waitForOfferId(idleRiderId, idleRiderToken, order3, Duration.ofSeconds(4));
        assertThat(idleOfferId).isNotBlank();
    }

    private String waitForOfferId(String riderId, String riderToken, String orderId, Duration timeout) throws Exception {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                            .header("Authorization", "Bearer " + riderToken))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode offers = objectMapper.readTree(res.getResponse().getContentAsString()).get("offers");
            for (JsonNode offer : offers) {
                if (orderId.equals(offer.get("order_id").asText())) {
                    return offer.get("offer_id").asText();
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for offer on order " + orderId + " for rider " + riderId);
    }

    private void pingLocation(String riderId, String riderToken, double lat, double lng) throws Exception {
        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": " + lat + ", \"lng\": " + lng + "}"))
                .andExpect(status().isOk());
    }

    private String createOrder(String customerToken, String restaurantId, double dropLat, double dropLng) throws Exception {
        String body = """
                {
                  "restaurant_id": "%s",
                  "total": 20.00,
                  "delivery_lat": %s,
                  "delivery_lng": %s
                }
                """.formatted(restaurantId, dropLat, dropLng);

        MvcResult res = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "p6-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asText();
    }

    private String createPaidAcceptedReadyOrder(
            String customerToken,
            String restaurantId,
            String restaurantToken,
            double dropLat,
            double dropLng
    ) throws Exception {
        String orderId = createOrder(customerToken, restaurantId, dropLat, dropLng);
        String webhook = """
                {"id": "evt_%s", "type": "payment.succeeded", "data": {"order_id": "%s", "amount": 20.00}}
                """.formatted(UUID.randomUUID(), orderId);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(webhook, Instant.now().getEpochSecond()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhook))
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
