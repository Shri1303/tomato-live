package com.tomato.live;

import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.Role;
import com.tomato.live.location.RiderLocationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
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
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@TestPropertySource(properties = {
        "tomato.eval.hooks-enabled=true",
        "tomato.payment.webhook-secret=whsec_aiopen_r2_test",
        "tomato.dispatch.sweeper-interval-ms=60000",
        "tomato.rate-limit.enabled=true",
        "tomato.rate-limit.window-seconds=60",
        "tomato.rate-limit.support-limit=3",
        "spring.ai.openai.api-key=not-configured"
})
class Phase7EdgeCasesIT {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private RiderLocationService locationService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JwtEncoder jwtEncoder;

    // -------------------------------------------------------------------------
    // 1. Auth & Security Edge Cases
    // -------------------------------------------------------------------------

    @Test
    void expiredTamperedTokensAndRoleRestrictionsReturnUnifiedProblemDetails() throws Exception {
        // Expired JWT (well beyond Spring Security's default 60s clock skew)
        Instant expiredAt = Instant.now().minusSeconds(180);
        JwtClaimsSet expiredClaims = JwtClaimsSet.builder()
                .issuer("tomato-live")
                .issuedAt(expiredAt.minusSeconds(60))
                .expiresAt(expiredAt)
                .subject(UUID.randomUUID().toString())
                .claim("roles", List.of(Role.CUSTOMER.name()))
                .build();
        String expiredToken = jwtEncoder.encode(
                JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), expiredClaims)
        ).getTokenValue();

        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + expiredToken))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // Malformed / tampered JWT
        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer invalid.jwt.signature"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // Rider cannot place customer orders -> 403
        JsonNode actors = createActors(1, 1, 0, 26.9124, 75.7873, 2);
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + riderToken)
                        .header("Idempotency-Key", "rider-order-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"restaurant_id": "%s", "total": 12.00}
                                """.formatted(restaurantId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    // -------------------------------------------------------------------------
    // 2. Order Creation, Per-Customer Idempotency & Validation Edge Cases
    // -------------------------------------------------------------------------

    @Test
    void idempotencyKeyIsScopedPerCustomerAndOrderValidationRejectsBadInputs() throws Exception {
        JsonNode actors = createActors(0, 1, 2, 23.0225, 72.5714, 2);
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String customerAToken = actors.get("customers").get(0).get("token").asText();
        String customerBToken = actors.get("customers").get(1).get("token").asText();

        // Missing Idempotency-Key header -> 400
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"restaurant_id": "%s", "total": 15.00}
                                """.formatted(restaurantId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        // Blank Idempotency-Key header -> 400 MISSING_IDEMPOTENCY_KEY
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerAToken)
                        .header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"restaurant_id": "%s", "total": 15.00}
                                """.formatted(restaurantId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_IDEMPOTENCY_KEY"));

        // Nonexistent restaurant -> 404 RESTAURANT_NOT_FOUND
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerAToken)
                        .header("Idempotency-Key", "missing-rest-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"restaurant_id": "%s", "total": 15.00}
                                """.formatted(UUID.randomUUID())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESTAURANT_NOT_FOUND"));

        // Neither items nor total provided -> 400 INVALID_ORDER_TOTAL
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerAToken)
                        .header("Idempotency-Key", "no-total-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"restaurant_id": "%s"}
                                """.formatted(restaurantId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ORDER_TOTAL"));

        // Same Idempotency-Key across two different customers creates two distinct orders
        // Also verifies nested delivery:{lat,lng} coordinate binding
        String sharedKey = "shared-key-" + UUID.randomUUID();
        String body = """
                {
                  "restaurant_id": "%s",
                  "total": 18.00,
                  "delivery": {"lat": 23.0300, "lng": 72.5800}
                }
                """.formatted(restaurantId);

        MvcResult resA = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerAToken)
                        .header("Idempotency-Key", sharedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.delivery_lat").value(23.0300))
                .andExpect(jsonPath("$.delivery_lng").value(72.5800))
                .andReturn();

        MvcResult resB = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerBToken)
                        .header("Idempotency-Key", sharedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();

        String orderA = objectMapper.readTree(resA.getResponse().getContentAsString()).get("id").asText();
        String orderB = objectMapper.readTree(resB.getResponse().getContentAsString()).get("id").asText();
        assertThat(orderA).isNotEqualTo(orderB);
    }

    // -------------------------------------------------------------------------
    // 3. Cancellation Rules, Offer Superseding & Capacity/Redis Cleanup
    // -------------------------------------------------------------------------

    @Test
    void cancellationRulesSupersedeOffersDecrementCapacityAndCleanRedisActiveSet() throws Exception {
        double baseLat = 15.2993;
        double baseLng = 74.1240;
        JsonNode actors = createActors(1, 2, 1, baseLat, baseLng, 2);

        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String rest1Id = actors.get("restaurants").get(0).get("id").asText();
        String rest1Token = actors.get("restaurants").get(0).get("token").asText();
        String rest2Token = actors.get("restaurants").get(1).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();

        jdbcTemplate.update("UPDATE restaurants SET lat = ?, lng = ? WHERE id = ?::uuid",
                baseLat, baseLng, rest1Id);

        // 1. Customer can cancel a PLACED order with a reason
        String cancelOrder1 = createOrder(customerToken, rest1Id, baseLat + 0.005, baseLng);
        mockMvc.perform(post("/api/orders/" + cancelOrder1 + "/status")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CANCELLED\", \"reason\": \"Changed mind\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelled_at").isNotEmpty());

        // 2. Wrong restaurant cannot accept another restaurant's paid order -> 403
        String order2 = createOrder(customerToken, rest1Id, baseLat + 0.005, baseLng);
        payOrder(order2, "payment.succeeded", 20.00);
        mockMvc.perform(post("/api/orders/" + order2 + "/status")
                        .header("Authorization", "Bearer " + rest2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 3. Move order2 to READY -> worker offers it to rider -> customer cannot cancel READY -> 409
        updateStatus(order2, rest1Token, "ACCEPTED");
        updateStatus(order2, rest1Token, "READY");
        String pendingOfferId = waitForOfferId(riderId, riderToken, order2, Duration.ofSeconds(5));

        mockMvc.perform(post("/api/orders/" + order2 + "/status")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CANCELLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CANCELLATION_NOT_ALLOWED"));

        // 4. Restaurant cancels READY order -> pending offer becomes SUPERSEDED & rider accept fails 409
        mockMvc.perform(post("/api/orders/" + order2 + "/status")
                        .header("Authorization", "Bearer " + rest1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CANCELLED\", \"reason\": \"Out of ingredients\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        String offerStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM dispatch_offers WHERE id = ?::uuid", String.class, pendingOfferId);
        assertThat(offerStatus).isEqualTo("SUPERSEDED");

        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + pendingOfferId + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_NOT_PENDING"));

        // 5. Assigned READY order cancelled by restaurant -> frees rider capacity & removes from Redis active set
        String order3 = createPaidAcceptedReadyOrder(customerToken, rest1Id, rest1Token, baseLat + 0.004, baseLng);
        String offer3 = waitForOfferId(riderId, riderToken, order3, Duration.ofSeconds(5));
        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer3 + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk());

        assertThat(redisTemplate.opsForSet().isMember("tomato:rider:active-orders:" + riderId, order3)).isTrue();

        updateStatus(order3, rest1Token, "CANCELLED");

        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT active_order_count FROM riders WHERE id = ?::uuid", Integer.class, riderId);
        assertThat(activeCount).isEqualTo(0);
        assertThat(redisTemplate.opsForSet().isMember("tomato:rider:active-orders:" + riderId, order3)).isFalse();

        // 6. PICKED_UP order cannot be cancelled even by restaurant -> 409 ILLEGAL_STATUS_TRANSITION
        String order4 = createPaidAcceptedReadyOrder(customerToken, rest1Id, rest1Token, baseLat + 0.004, baseLng);
        String offer4 = waitForOfferId(riderId, riderToken, order4, Duration.ofSeconds(5));
        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer4 + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk());
        updateStatus(order4, riderToken, "PICKED_UP");

        mockMvc.perform(post("/api/orders/" + order4 + "/status")
                        .header("Authorization", "Bearer " + rest1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"CANCELLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATUS_TRANSITION"));
    }

    // -------------------------------------------------------------------------
    // 4. Pickup Guards (Unassigned Order & Wrong Rider)
    // -------------------------------------------------------------------------

    @Test
    void pickupGuardsRejectUnassignedOrderAndWrongRider() throws Exception {
        double baseLat = 11.0168;
        double baseLng = 76.9558;
        JsonNode actors = createActors(2, 1, 1, baseLat, baseLng, 2);

        String rider1Id = actors.get("riders").get(0).get("id").asText();
        String rider1Token = actors.get("riders").get(0).get("token").asText();
        String rider2Id = actors.get("riders").get(1).get("id").asText();
        String rider2Token = actors.get("riders").get(1).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();
        String adminToken = jwtService.issueToken(UUID.randomUUID(), Role.ADMIN);

        // Take both riders offline so order remains unassigned in READY
        takeRiderOfflineInRedis(rider1Id);
        takeRiderOfflineInRedis(rider2Id);

        String orderId = createPaidAcceptedReadyOrder(customerToken, restId, restToken, baseLat + 0.003, baseLng);

        // Unassigned rider cannot PICKED_UP -> 403
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"PICKED_UP\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // Admin calling PICKED_UP on unassigned order -> 409 RIDER_NOT_ASSIGNED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"PICKED_UP\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RIDER_NOT_ASSIGNED"));

        // Assign rider1; rider2 must still be rejected -> 403
        jdbcTemplate.update("UPDATE orders SET rider_id = ?::uuid WHERE id = ?::uuid", rider1Id, orderId);
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + rider2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"PICKED_UP\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    // -------------------------------------------------------------------------
    // 5. Payment Webhook Edge Cases
    // -------------------------------------------------------------------------

    @Test
    void paymentWebhookRejectsMissingSignatureFutureTimestampMalformedJsonAndHandlesRetryLifecycle() throws Exception {
        JsonNode actors = createActors(0, 1, 1, 21.1458, 79.0882, 2);
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();
        String orderId = createOrder(customerToken, restId, 21.1500, 79.0900);

        String samplePayload = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":20.00}}
                """.formatted(UUID.randomUUID(), orderId).trim();

        // 1. Missing X-Signature -> 401 MISSING_WEBHOOK_SIGNATURE
        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(samplePayload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("MISSING_WEBHOOK_SIGNATURE"));

        // 2. Future timestamp (+600s drift) -> 401 WEBHOOK_TIMESTAMP_EXPIRED
        long futureTs = Instant.now().getEpochSecond() + 600;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(samplePayload, futureTs))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(samplePayload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("WEBHOOK_TIMESTAMP_EXPIRED"));

        // 3. Valid signature on malformed JSON -> 400 INVALID_WEBHOOK_PAYLOAD
        String brokenJson = "{not-valid-json";
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(brokenJson, Instant.now().getEpochSecond()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(brokenJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_WEBHOOK_PAYLOAD"));

        // 4. Valid signature for unknown order_id -> 404 ORDER_NOT_FOUND
        String missingOrderPayload = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":20.00}}
                """.formatted(UUID.randomUUID(), UUID.randomUUID()).trim();
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(missingOrderPayload, Instant.now().getEpochSecond()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(missingOrderPayload))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));

        // 5. payment.failed sets FAILED and still blocks restaurant ACCEPTED
        payOrder(orderId, "payment.failed", 20.00);
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment_status").value("FAILED"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));

        // 6. Retry payment.succeeded (new event id) upgrades FAILED -> SUCCEEDED
        payOrder(orderId, "payment.succeeded", 20.00);
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment_status").value("SUCCEEDED"));

        // 7. Out-of-order late payment.failed must NOT downgrade SUCCEEDED
        payOrder(orderId, "payment.failed", 20.00);
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment_status").value("SUCCEEDED"));

        // 8. Unknown event type is audited cleanly without mutating payment_status
        payOrder(orderId, "payment.refunded", 20.00);
        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE order_id = ?::uuid", Integer.class, orderId);
        assertThat(auditCount).isEqualTo(4);
    }

    // -------------------------------------------------------------------------
    // 6. Location Pre-Seeding, Cross-Rider Guard, Validation & Idle Gate
    // -------------------------------------------------------------------------

    @Test
    void locationPreSeedingGuardsValidationAndIdleRedisGateWorkProperly() throws Exception {
        double baseLat = 9.9312;
        double baseLng = 76.2673;
        JsonNode actors = createActors(2, 0, 0, baseLat, baseLng, 2);

        String rider1Id = actors.get("riders").get(0).get("id").asText();
        String rider1Token = actors.get("riders").get(0).get("token").asText();
        String rider2Id = actors.get("riders").get(1).get("id").asText();
        String adminToken = jwtService.issueToken(UUID.randomUUID(), Role.ADMIN);

        // 1. Eval riders are immediately ONLINE in DB and Redis GEO before their first ping
        assertThat(locationService.isOnline(UUID.fromString(rider1Id))).isTrue();
        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM riders WHERE id = ?::uuid", String.class, rider1Id);
        assertThat(dbStatus).isEqualTo("ONLINE");

        // 2. Rider 1 cannot update Rider 2's location -> 403
        mockMvc.perform(post("/api/riders/" + rider2Id + "/location")
                        .header("Authorization", "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": 9.9315, \"lng\": 76.2675}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 3. Out-of-range coordinates -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/riders/" + rider1Id + "/location")
                        .header("Authorization", "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": 95.0, \"lng\": 76.2675}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // 4. Unknown rider UUID (via ADMIN) -> 404 RIDER_NOT_FOUND
        UUID missingRider = UUID.randomUUID();
        mockMvc.perform(post("/api/riders/" + missingRider + "/location")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": 9.9315, \"lng\": 76.2675}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RIDER_NOT_FOUND"));
        assertThat(redisTemplate.hasKey("tomato:rider:db-sync:" + missingRider)).isFalse();

        // 5. Idle rider location ping keeps Redis active-orders set empty
        mockMvc.perform(post("/api/riders/" + rider1Id + "/location")
                        .header("Authorization", "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\": 9.9320, \"lng\": 76.2680}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ONLINE"));

        Long activeSetSize = redisTemplate.opsForSet().size("tomato:rider:active-orders:" + rider1Id);
        assertThat(activeSetSize == null ? 0L : activeSetSize).isEqualTo(0L);
    }

    // -------------------------------------------------------------------------
    // 7. Dispatch Offer Boundary Edge Cases
    // -------------------------------------------------------------------------

    @Test
    void dispatchRejectsCrossRiderOffersExpiredPendingBeforeSweeperAndDoubleAccept() throws Exception {
        double baseLat = 25.5941;
        double baseLng = 85.1376;
        JsonNode actors = createActors(2, 1, 1, baseLat, baseLng, 2);

        String rider1Id = actors.get("riders").get(0).get("id").asText();
        String rider1Token = actors.get("riders").get(0).get("token").asText();
        String rider2Id = actors.get("riders").get(1).get("id").asText();
        String rider2Token = actors.get("riders").get(1).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();

        // Keep both riders out of Redis GEO so worker does not race our manually seeded offers
        takeRiderOfflineInRedis(rider1Id);
        takeRiderOfflineInRedis(rider2Id);

        String order1 = createPaidAcceptedReadyOrder(customerToken, restId, restToken, baseLat + 0.005, baseLng);
        String order2 = createPaidAcceptedReadyOrder(customerToken, restId, restToken, baseLat + 0.006, baseLng);

        // 1. Cross-rider GET offers -> 403
        mockMvc.perform(get("/api/riders/" + rider2Id + "/offers")
                        .header("Authorization", "Bearer " + rider1Token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 2. Seed a PENDING offer whose expires_at already passed (before sweeper flips status)
        UUID stalePendingOffer = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO dispatch_offers (id, order_id, rider_id, status, attempt_number, distance_meters, expires_at)
                VALUES (?::uuid, ?::uuid, ?::uuid, 'PENDING', 1, 200.0, NOW() - INTERVAL '5 seconds')
                """, stalePendingOffer.toString(), order1, rider1Id);

        mockMvc.perform(post("/api/riders/" + rider1Id + "/offers/" + stalePendingOffer + "/accept")
                        .header("Authorization", "Bearer " + rider1Token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_EXPIRED"));

        // 3. Seed a valid offer for rider1; rider2 cannot accept it even under rider2's own path -> 403
        UUID validOffer = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO dispatch_offers (id, order_id, rider_id, status, attempt_number, distance_meters, expires_at)
                VALUES (?::uuid, ?::uuid, ?::uuid, 'PENDING', 1, 150.0, NOW() + INTERVAL '30 seconds')
                """, validOffer.toString(), order2, rider1Id);

        mockMvc.perform(post("/api/riders/" + rider2Id + "/offers/" + validOffer + "/accept")
                        .header("Authorization", "Bearer " + rider2Token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 4. Rider1 accepts -> 200 & Redis active-orders updated; second accept -> 409 OFFER_NOT_PENDING
        mockMvc.perform(post("/api/riders/" + rider1Id + "/offers/" + validOffer + "/accept")
                        .header("Authorization", "Bearer " + rider1Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        assertThat(redisTemplate.opsForSet().isMember("tomato:rider:active-orders:" + rider1Id, order2)).isTrue();

        mockMvc.perform(post("/api/riders/" + rider1Id + "/offers/" + validOffer + "/accept")
                        .header("Authorization", "Bearer " + rider1Token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_NOT_PENDING"));

        // 5. Completing PICKED_UP -> DELIVERED cleans Redis active-orders set and decrements capacity
        updateStatus(order2, rider1Token, "PICKED_UP");
        updateStatus(order2, rider1Token, "DELIVERED");

        assertThat(redisTemplate.opsForSet().isMember("tomato:rider:active-orders:" + rider1Id, order2)).isFalse();
        Integer activeCount = jdbcTemplate.queryForObject(
                "SELECT active_order_count FROM riders WHERE id = ?::uuid", Integer.class, rider1Id);
        assertThat(activeCount).isEqualTo(0);
    }

    // -------------------------------------------------------------------------
    // 8. SSE Tracking Edge Cases (404 & Terminal Order Immediate Snapshot/Close)
    // -------------------------------------------------------------------------

    @Test
    void trackingReturns404ForMissingOrderAndImmediatelyCompletesForDeliveredOrder() throws Exception {
        JsonNode actors = createActors(1, 1, 1, 30.7333, 76.7794, 2);
        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();

        // 1. Missing order -> 404
        mockMvc.perform(get("/api/orders/" + UUID.randomUUID() + "/track")
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));

        // 2. Deliver an order completely, then subscribe -> immediate snapshot with eta_seconds=0 & clean completion
        takeRiderOfflineInRedis(riderId);
        String orderId = createPaidAcceptedReadyOrder(customerToken, restId, restToken, 30.7400, 76.7800);
        jdbcTemplate.update("UPDATE orders SET rider_id = ?::uuid WHERE id = ?::uuid", riderId, orderId);
        jdbcTemplate.update("UPDATE riders SET active_order_count = 1 WHERE id = ?::uuid", riderId);
        updateStatus(orderId, riderToken, "PICKED_UP");
        updateStatus(orderId, riderToken, "DELIVERED");

        MvcResult asyncResult = mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + customerToken)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        asyncResult.getAsyncResult(5000);

        mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("snapshot")))
                .andExpect(content().string(containsString("\"status\":\"DELIVERED\"")))
                .andExpect(content().string(containsString("\"eta_seconds\":0")));
    }

    // -------------------------------------------------------------------------
    // 9. AI Support Edge Cases, All Delay Classifications & Ops Endpoint Auth
    // -------------------------------------------------------------------------

    @Test
    void supportValidatesInputExtractsInlineUuidClassifiesAllDelayReasonsAndGuardsOpsEndpoint() throws Exception {
        JsonNode actors = createActors(1, 1, 1, 22.7196, 75.8577, 2);
        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();

        takeRiderOfflineInRedis(riderId);

        // 1. Blank question & message -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + freshAdminToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // 2. PAYMENT_PENDING + inline UUID extraction via `message` alias (no explicit order_id field)
        String orderId = createOrder(customerToken, restId, 22.7250, 75.8600);
        jdbcTemplate.update(
                "UPDATE orders SET placed_at = NOW() - INTERVAL '5 minutes' WHERE id = ?::uuid", orderId);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message": "Can you check order %s for me?"}
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId))
                .andExpect(jsonPath("$.delay_classification.reason").value("PAYMENT_PENDING"))
                .andExpect(jsonPath("$.delay_classification.is_delayed").value(true));

        // 3. RESTAURANT_CONFIRMATION_DELAY (paid 5 min ago, still PLACED)
        payOrder(orderId, "payment.succeeded", 20.00);
        jdbcTemplate.update(
                "UPDATE orders SET paid_at = NOW() - INTERVAL '5 minutes' WHERE id = ?::uuid", orderId);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + freshAdminToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id": "%s", "question": "Why has the restaurant not confirmed?"}
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_classification.reason").value("RESTAURANT_CONFIRMATION_DELAY"))
                .andExpect(jsonPath("$.delay_classification.is_delayed").value(true));

        // 4. RIDER_OFFLINE (PICKED_UP while assigned rider heartbeat is absent from Redis)
        updateStatus(orderId, restToken, "ACCEPTED");
        updateStatus(orderId, restToken, "READY");
        jdbcTemplate.update("UPDATE orders SET rider_id = ?::uuid WHERE id = ?::uuid", riderId, orderId);
        jdbcTemplate.update("UPDATE riders SET active_order_count = 1 WHERE id = ?::uuid", riderId);
        updateStatus(orderId, riderToken, "PICKED_UP");

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + freshAdminToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id": "%s", "question": "My rider stopped moving"}
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_classification.reason").value("RIDER_OFFLINE"))
                .andExpect(jsonPath("$.delay_classification.is_delayed").value(true));

        // 5. DELIVERED -> DelayReason.NONE, is_delayed = false
        updateStatus(orderId, riderToken, "DELIVERED");
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + freshAdminToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id": "%s", "question": "Is it delivered?"}
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_classification.reason").value("NONE"))
                .andExpect(jsonPath("$.delay_classification.is_delayed").value(false));

        // 6. CANCELLED -> DelayReason.ORDER_CANCELLED
        String cancelledOrder = createOrder(customerToken, restId, 22.7250, 75.8600);
        updateStatus(cancelledOrder, customerToken, "CANCELLED");
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + freshAdminToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id": "%s", "question": "What happened to my order?"}
                                """.formatted(cancelledOrder)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_classification.reason").value("ORDER_CANCELLED"));

        // 7. GET /api/support/ops/delays: CUSTOMER blocked (403), ADMIN succeeds & filters by reason
        mockMvc.perform(get("/api/support/ops/delays")
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(get("/api/support/ops/delays")
                        .param("reason", "RIDER_OFFLINE")
                        .header("Authorization", "Bearer " + freshAdminToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$[0].delay_reason").value("RIDER_OFFLINE"));
    }

    // -------------------------------------------------------------------------
    // 10. Rate Limiter Per-Actor Isolation & Exempt Endpoints
    // -------------------------------------------------------------------------

    @Test
    void rateLimiterIsolatesActorsAndExemptsEvalAndPaymentWebhookEndpoints() throws Exception {
        JsonNode actors = createActors(0, 1, 2, 19.9975, 73.7898, 2);
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String customerAToken = actors.get("customers").get(0).get("token").asText();
        String customerBToken = actors.get("customers").get(1).get("token").asText();

        String orderA = createOrder(customerAToken, restId, 20.001, 73.791);
        String orderB = createOrder(customerBToken, restId, 20.002, 73.792);

        String askA = "{\"order_id\": \"" + orderA + "\", \"question\": \"Status?\"}";
        String askB = "{\"order_id\": \"" + orderB + "\", \"question\": \"Status?\"}";

        // Customer A exhausts support-limit (3) and hits 429 on 4th request
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", "Bearer " + customerAToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(askA))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerAToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(askA))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));

        // Customer B is completely unaffected in their own actor bucket -> 200 OK
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerBToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(askB))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Limit", "3"));

        // Exempt endpoints must NOT emit rate-limit headers
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":0,\"restaurants\":0,\"customers\":1,\"near\":{\"lat\":19.99,\"lng\":73.78}}"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("X-RateLimit-Limit"));

        String webhookBody = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":20.00}}
                """.formatted(UUID.randomUUID(), orderA).trim();
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(webhookBody, Instant.now().getEpochSecond()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("X-RateLimit-Limit"));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private String freshAdminToken() {
        return jwtService.issueToken(UUID.randomUUID(), Role.ADMIN);
    }

    private void takeRiderOfflineInRedis(String riderId) {
        redisTemplate.delete("tomato:rider:heartbeat:" + riderId);
        redisTemplate.opsForGeo().remove(RiderLocationService.GEO_KEY, riderId);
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
                        .header("Idempotency-Key", "p7-" + UUID.randomUUID())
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
        payOrder(orderId, "payment.succeeded", 20.00);
        updateStatus(orderId, restaurantToken, "ACCEPTED");
        updateStatus(orderId, restaurantToken, "READY");
        return orderId;
    }

    private void payOrder(String orderId, String eventType, double amount) throws Exception {
        String webhook = """
                {"id":"evt_%s","type":"%s","data":{"order_id":"%s","amount":%s}}
                """.formatted(UUID.randomUUID(), eventType, orderId, amount).trim();

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(webhook, Instant.now().getEpochSecond()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhook))
                .andExpect(status().isOk());
    }

    private void updateStatus(String orderId, String token, String status) throws Exception {
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"" + status + "\"}"))
                .andExpect(status().isOk());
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
