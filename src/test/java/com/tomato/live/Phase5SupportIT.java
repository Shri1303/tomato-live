package com.tomato.live;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.auth.Role;
import com.tomato.live.location.RiderLocationService;
import com.tomato.live.support.DelayClassifier;
import com.tomato.live.support.OrderSupportTools;
import com.tomato.live.support.SupportRepository;
import com.tomato.live.tracking.TrackingService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@TestPropertySource(properties = {
        "tomato.eval.hooks-enabled=true",
        "tomato.payment.webhook-secret=whsec_aiopen_r2_test",
        "spring.ai.openai.api-key=not-configured"
})
class Phase5SupportIT {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SupportRepository supportRepository;

    @Autowired
    private RiderLocationService locationService;

    @Autowired
    private TrackingService trackingService;

    @Autowired
    private DelayClassifier delayClassifier;

    @Test
    void springAiRegistersAllSupportToolCallbacks() {
        OrderSupportTools tools = new OrderSupportTools(
                new CurrentActor(UUID.randomUUID(), Role.ADMIN),
                supportRepository,
                locationService,
                trackingService,
                delayClassifier
        );

        ToolCallback[] callbacks = ToolCallbacks.from(tools);
        assertThat(Arrays.stream(callbacks).map(cb -> cb.getToolDefinition().name()))
                .containsExactlyInAnyOrder("getOrderSnapshot", "getLiveTrackingAndEta", "diagnoseOrderDelay");
    }

    @Test
    void supportAskReturnsGroundedStatusClassifiesDelaysAndLogsForOps() throws Exception {
        JsonNode actors = createActors(1, 1, 2);
        String customerToken = actors.get("customers").get(0).get("token").asText();
        String otherCustomerToken = actors.get("customers").get(1).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String restaurantToken = actors.get("restaurants").get(0).get("token").asText();
        String riderId = actors.get("riders").get(0).get("id").asText();

        String orderId = createOrder(customerToken, restaurantId);

        // 1. Cross-customer access blocked with 403
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + otherCustomerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id": "%s", "question": "Where is my order?"}
                                """.formatted(orderId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 2. Nonexistent order never invents a status
        UUID missingId = UUID.randomUUID();
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id": "%s", "question": "Where is my order?"}
                                """.formatted(missingId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").doesNotExist())
                .andExpect(jsonPath("$.grounded").value(true))
                .andExpect(jsonPath("$.answer").value(org.hamcrest.Matchers.containsString("could not find")));

        // 3. Pay and accept order, then backdate accepted_at by 22 minutes -> KITCHEN_PREP_DELAY
        payOrder(orderId, 15.00);
        updateStatus(orderId, restaurantToken, "ACCEPTED");
        jdbcTemplate.update(
                "UPDATE orders SET accepted_at = NOW() - INTERVAL '22 minutes' WHERE id = ?::uuid",
                orderId
        );

        // Omit order_id in payload to verify automatic latest-order resolution for customer
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"Why is my order late?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.grounded").value(true))
                .andExpect(jsonPath("$.delay_classification.reason").value("KITCHEN_PREP_DELAY"))
                .andExpect(jsonPath("$.delay_classification.is_delayed").value(true))
                .andExpect(jsonPath("$.tools_called").isNotEmpty());

        // 4. Mark READY with an expired offer -> DISPATCH_TIMEOUT_RETRIES
        updateStatus(orderId, restaurantToken, "READY");
        jdbcTemplate.update("""
                INSERT INTO dispatch_offers (order_id, rider_id, status, attempt_number, distance_meters, expires_at, responded_at)
                VALUES (?::uuid, ?::uuid, 'EXPIRED', 1, 350.0, NOW() - INTERVAL '1 minute', NOW() - INTERVAL '1 minute')
                """, orderId, riderId);

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"order_id": "%s", "question": "Where is my rider?"}
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.delay_classification.reason").value("DISPATCH_TIMEOUT_RETRIES"))
                .andExpect(jsonPath("$.delay_classification.is_delayed").value(true));

        // 5. Verify both delay classifications were persisted for ops
        Integer loggedRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM support_delay_classifications WHERE order_id = ?::uuid",
                Integer.class, orderId);
        assertThat(loggedRows).isEqualTo(2);
    }

    private String createOrder(String customerToken, String restaurantId) throws Exception {
        String body = """
                {
                  "restaurant_id": "%s",
                  "total": 15.00,
                  "delivery_lat": 19.0850,
                  "delivery_lng": 72.8850
                }
                """.formatted(restaurantId);

        MvcResult res = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "p5-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asText();
    }

    private void payOrder(String orderId, double amount) throws Exception {
        String webhook = """
                {
                  "id": "evt_%s",
                  "type": "payment.succeeded",
                  "data": {"order_id": "%s", "amount": %s}
                }
                """.formatted(UUID.randomUUID(), orderId, amount);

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
