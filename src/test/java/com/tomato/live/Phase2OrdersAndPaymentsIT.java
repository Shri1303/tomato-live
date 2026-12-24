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
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
        "tomato.payment.webhook-secret=whsec_aiopen_r2_test"
})
class Phase2OrdersAndPaymentsIT {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void fullOrderLifecycleWithPaymentGateAndIllegalTransitionsRejected() throws Exception {
        JsonNode actors = createActors(1, 1, 2);
        String customerToken = actors.get("customers").get(0).get("token").asText();
        String otherCustomerToken = actors.get("customers").get(1).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String restaurantToken = actors.get("restaurants").get(0).get("token").asText();
        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();

        String idempotencyKey = "order-key-" + UUID.randomUUID();
        String createBody = """
                {
                  "restaurant_id": "%s",
                  "items": [
                    {"name": "Margherita Pizza", "quantity": 2, "price": 12.50}
                  ],
                  "delivery_lat": 19.0800,
                  "delivery_lng": 72.8800,
                  "delivery_address": "123 Linking Road"
                }
                """.formatted(restaurantId);

        // 1. Create order -> 201 Created, status PLACED, total 25.00
        MvcResult createRes = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(25.00))
                .andExpect(jsonPath("$.payment_status").value("PENDING"))
                .andReturn();

        String orderId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asText();

        // 2. Retry with same Idempotency-Key -> 200 OK, exact same order id
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId));

        // 3. Another customer cannot inspect this order -> 403
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + otherCustomerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 4. Restaurant cannot accept before payment succeeds -> 409 PAYMENT_REQUIRED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));

        // 5. Forged payment webhook rejected -> 401
        String webhookBody = """
                {
                  "id": "evt_%s",
                  "type": "payment.succeeded",
                  "data": {
                    "order_id": "%s",
                    "amount": 25.00
                  }
                }
                """.formatted(UUID.randomUUID(), orderId);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=" + "0".repeat(64))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_WEBHOOK_SIGNATURE"));

        // 6. Expired timestamp webhook rejected -> 401
        long expiredTs = Instant.now().getEpochSecond() - 600;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(webhookBody, expiredTs))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("WEBHOOK_TIMESTAMP_EXPIRED"));

        // 7. Valid signed webhook succeeds -> unlocks ACCEPTED
        String validSig = sign(webhookBody, Instant.now().getEpochSecond());
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        // 8. Duplicate event id replay is idempotent (no duplicate DB insert)
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("already_processed"));

        Integer eventRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE order_id = ?::uuid", Integer.class, orderId);
        assertThat(eventRows).isEqualTo(1);

        // 9. Illegal skip PLACED -> READY rejected -> 409
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATUS_TRANSITION"));

        // 10. Legal progression: PLACED -> ACCEPTED -> READY
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // Simulate Phase 3 rider assignment directly in DB to verify PICKED_UP -> DELIVERED
        jdbcTemplate.update("UPDATE orders SET rider_id = ?::uuid WHERE id = ?::uuid", riderId, orderId);
        jdbcTemplate.update("UPDATE riders SET active_order_count = 1 WHERE id = ?::uuid", riderId);

        // 11. Rider progresses READY -> PICKED_UP -> DELIVERED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        // Verify rider active_order_count decremented back to 0 on DELIVERED
        Integer activeOrders = jdbcTemplate.queryForObject(
                "SELECT active_order_count FROM riders WHERE id = ?::uuid", Integer.class, riderId);
        assertThat(activeOrders).isEqualTo(0);

        // 12. DELIVERED -> CANCELLED rejected -> 409
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CANCELLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATUS_TRANSITION"));
    }

    @Test
    void parallelIdempotentOrderCreationCreatesExactlyOneOrder() throws Exception {
        JsonNode actors = createActors(0, 1, 1);
        String customerToken = actors.get("customers").get(0).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String sharedKey = "race-key-" + UUID.randomUUID();
        String body = """
                {
                  "restaurant_id": "%s",
                  "total": 19.99,
                  "delivery_lat": 19.0760,
                  "delivery_lng": 72.8777
                }
                """.formatted(restaurantId);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> tasks = java.util.stream.IntStream.range(0, 8)
                    .<Callable<String>>mapToObj(i -> () -> {
                        MvcResult res = mockMvc.perform(post("/api/orders")
                                        .header("Authorization", "Bearer " + customerToken)
                                        .header("Idempotency-Key", sharedKey)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(body))
                                .andExpect(status().is2xxSuccessful())
                                .andReturn();
                        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asText();
                    })
                    .toList();

            List<Future<String>> futures = pool.invokeAll(tasks);
            List<String> returnedIds = futures.stream().map(f -> {
                try {
                    return f.get();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }).distinct().toList();

            assertThat(returnedIds).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode createActors(int riders, int restaurants, int customers) throws Exception {
        String payload = """
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "near": {"lat": 19.0760, "lng": 72.8777},
                  "rider_capacity": 2
                }
                """.formatted(riders, restaurants, customers);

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
