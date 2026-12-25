package com.tomato.live;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@TestPropertySource(properties = {
        "tomato.eval.hooks-enabled=true",
        "tomato.payment.webhook-secret=whsec_aiopen_r2_test",
        "tomato.dispatch.sweeper-interval-ms=250"
})
class Phase4TrackingIT {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private record SseFrame(String event, JsonNode data) {}

    @Test
    void customerReceivesSnapshotLiveLocationDecreasingEtaAndTerminalClose() throws Exception {
        double restLat = 13.0827;
        double restLng = 80.2707;
        double dropLat = 13.1027; // ~2.22 km north of restaurant
        double dropLng = 80.2707;

        JsonNode actors = createActors(1, 1, 2, restLat, restLng);
        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String restaurantId = actors.get("restaurants").get(0).get("id").asText();
        String restaurantToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();
        String otherCustomerToken = actors.get("customers").get(1).get("token").asText();

        jdbcTemplate.update("UPDATE restaurants SET lat = ?, lng = ? WHERE id = ?::uuid",
                restLat, restLng, restaurantId);

        // Place, pay, accept, and mark READY (rider starts offline so we observe rider_assigned live)
        String orderId = createPaidAcceptedReadyOrder(customerToken, restaurantId, restaurantToken, dropLat, dropLng);

        // 1. Another customer must be denied with 403
        HttpResponse<String> forbiddenRes = httpClient.send(
                HttpRequest.newBuilder(uri("/api/orders/" + orderId + "/track"))
                        .header("Authorization", "Bearer " + otherCustomerToken)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(forbiddenRes.statusCode()).isEqualTo(403);

        // 2. Owner opens live SSE stream
        HttpResponse<InputStream> sseResponse = httpClient.send(
                HttpRequest.newBuilder(uri("/api/orders/" + orderId + "/track"))
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Accept", "text/event-stream")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofInputStream()
        );
        assertThat(sseResponse.statusCode()).isEqualTo(200);
        assertThat(sseResponse.headers().firstValue("content-type").orElse(""))
                .contains("text/event-stream");

        BlockingQueue<SseFrame> frames = new LinkedBlockingQueue<>();
        BlockingQueue<Boolean> streamClosed = new LinkedBlockingQueue<>();

        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(sseResponse.body(), StandardCharsets.UTF_8))) {
                String currentEvent = null;
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("event:")) {
                        currentEvent = line.substring("event:".length()).trim();
                    } else if (line.startsWith("data:")) {
                        String json = line.substring("data:".length()).trim();
                        frames.offer(new SseFrame(currentEvent, objectMapper.readTree(json)));
                    }
                }
            } catch (Exception ignored) {
                // Stream closed
            } finally {
                streamClosed.offer(true);
            }
        });

        try {
            // 3. Initial snapshot arrives immediately
            SseFrame snapshot = awaitEvent(frames, "snapshot", Duration.ofSeconds(5));
            assertThat(snapshot.data().get("order_id").asText()).isEqualTo(orderId);
            assertThat(snapshot.data().get("status").asText()).isEqualTo("READY");
            assertThat(snapshot.data().get("eta_seconds").asInt()).isPositive();

            // 4. Rider comes online at restaurant -> receives offer -> accepts
            pingLocation(riderId, riderToken, restLat, restLng);
            String offerId = waitForOfferId(riderId, riderToken, orderId, Duration.ofSeconds(5));
            postJson("/api/riders/" + riderId + "/offers/" + offerId + "/accept", riderToken, "{}", 200);

            SseFrame assigned = awaitEvent(frames, "rider_assigned", Duration.ofSeconds(5));
            assertThat(assigned.data().get("rider_id").asText()).isEqualTo(riderId);

            // 5. Rider marks PICKED_UP
            postJson("/api/orders/" + orderId + "/status", riderToken, "{\"status\":\"PICKED_UP\"}", 200);
            SseFrame pickedUp = awaitEvent(frames, "status_update", Duration.ofSeconds(5));
            assertThat(pickedUp.data().get("status").asText()).isEqualTo("PICKED_UP");

            // 6. Rider moves closer in two pings -> verify coordinates & strictly decreasing ETA
            pingLocation(riderId, riderToken, restLat + 0.0040, restLng); // ~1.78 km remaining
            SseFrame loc1 = awaitEvent(frames, "location_update", Duration.ofSeconds(5));
            int dist1 = loc1.data().get("distance_meters").asInt();
            int eta1 = loc1.data().get("eta_seconds").asInt();

            pingLocation(riderId, riderToken, restLat + 0.0150, restLng); // ~0.55 km remaining
            SseFrame loc2 = awaitEvent(frames, "location_update", Duration.ofSeconds(5));
            int dist2 = loc2.data().get("distance_meters").asInt();
            int eta2 = loc2.data().get("eta_seconds").asInt();

            assertThat(loc2.data().get("rider_location").get("lat").asDouble()).isEqualTo(restLat + 0.0150);
            assertThat(dist2).isLessThan(dist1);
            assertThat(eta2).isLessThan(eta1);

            // 7. Rider marks DELIVERED -> final status_update with eta_seconds=0 and clean stream EOF
            postJson("/api/orders/" + orderId + "/status", riderToken, "{\"status\":\"DELIVERED\"}", 200);
            SseFrame delivered = awaitEvent(frames, "status_update", Duration.ofSeconds(5));
            assertThat(delivered.data().get("status").asText()).isEqualTo("DELIVERED");
            assertThat(delivered.data().get("eta_seconds").asInt()).isEqualTo(0);

            assertThat(streamClosed.poll(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            reader.interrupt();
        }
    }

    private SseFrame awaitEvent(BlockingQueue<SseFrame> frames, String expectedEvent, Duration timeout) throws Exception {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            long remaining = deadline - System.currentTimeMillis();
            SseFrame frame = frames.poll(Math.max(50, remaining), TimeUnit.MILLISECONDS);
            if (frame != null && expectedEvent.equals(frame.event())) {
                return frame;
            }
        }
        throw new AssertionError("Timed out waiting for SSE event: " + expectedEvent);
    }

    private String waitForOfferId(String riderId, String riderToken, String orderId, Duration timeout) throws Exception {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> res = httpClient.send(
                    HttpRequest.newBuilder(uri("/api/riders/" + riderId + "/offers"))
                            .header("Authorization", "Bearer " + riderToken)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(res.statusCode()).isEqualTo(200);
            JsonNode offers = objectMapper.readTree(res.body()).get("offers");
            for (JsonNode offer : offers) {
                if (orderId.equals(offer.get("order_id").asText())) {
                    return offer.get("offer_id").asText();
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for dispatch offer for order " + orderId);
    }

    private void pingLocation(String riderId, String riderToken, double lat, double lng) throws Exception {
        postJson("/api/riders/" + riderId + "/location", riderToken,
                "{\"lat\":" + lat + ",\"lng\":" + lng + "}", 200);
    }

    private String createPaidAcceptedReadyOrder(
            String customerToken,
            String restaurantId,
            String restaurantToken,
            double dropLat,
            double dropLng
    ) throws Exception {
        String createBody = """
                {
                  "restaurant_id": "%s",
                  "total": 22.00,
                  "delivery_lat": %s,
                  "delivery_lng": %s
                }
                """.formatted(restaurantId, dropLat, dropLng);

        HttpResponse<String> createRes = httpClient.send(
                HttpRequest.newBuilder(uri("/api/orders"))
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "p4-" + UUID.randomUUID())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(createBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(createRes.statusCode()).isEqualTo(201);
        String orderId = objectMapper.readTree(createRes.body()).get("id").asText();

        String webhookBody = """
                {
                  "id": "evt_%s",
                  "type": "payment.succeeded",
                  "data": {
                    "order_id": "%s",
                    "amount": 22.00
                  }
                }
                """.formatted(UUID.randomUUID(), orderId);

        HttpResponse<String> webhookRes = httpClient.send(
                HttpRequest.newBuilder(uri("/api/payments/webhook"))
                        .header("X-Signature", sign(webhookBody, Instant.now().getEpochSecond()))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(webhookBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(webhookRes.statusCode()).isEqualTo(200);

        postJson("/api/orders/" + orderId + "/status", restaurantToken, "{\"status\":\"ACCEPTED\"}", 200);
        postJson("/api/orders/" + orderId + "/status", restaurantToken, "{\"status\":\"READY\"}", 200);
        return orderId;
    }

    private JsonNode createActors(int riders, int restaurants, int customers, double lat, double lng) throws Exception {
        String body = """
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "near": {"lat": %s, "lng": %s},
                  "rider_capacity": 2
                }
                """.formatted(riders, restaurants, customers, lat, lng);

        HttpResponse<String> res = httpClient.send(
                HttpRequest.newBuilder(uri("/api/eval/actors"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(res.statusCode()).isEqualTo(201);
        return objectMapper.readTree(res.body());
    }

    private void postJson(String path, String bearerToken, String body, int expectedStatus) throws Exception {
        HttpResponse<String> res = httpClient.send(
                HttpRequest.newBuilder(uri(path))
                        .header("Authorization", "Bearer " + bearerToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(res.statusCode()).isEqualTo(expectedStatus);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String sign(String body, long timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }
}
