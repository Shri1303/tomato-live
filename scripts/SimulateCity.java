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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * G2 Load & Movement Simulator for Tomato Live.
 *
 * Usage:
 *   java scripts/SimulateCity.java
 *   java scripts/SimulateCity.java --base-url http://localhost:8080 --orders 200 --riders 100 --capacity 2
 */
public class SimulateCity {

    private static final double CITY_LAT = 19.0760;
    private static final double CITY_LNG = 72.8777;

    record Actor(String id, String token) {}
    record Offer(String offerId, String orderId) {}

    private static final Pattern RIDER_PATTERN = Pattern.compile(
            "\"id\"\\s*:\\s*\"([0-9a-f\\-]+)\"\\s*,\\s*\"token\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"capacity\"\\s*:\\s*(\\d+)");
    private static final Pattern ACTOR_PATTERN = Pattern.compile(
            "\"id\"\\s*:\\s*\"([0-9a-f\\-]+)\"\\s*,\\s*\"token\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern OFFER_PATTERN = Pattern.compile(
            "\"offer_id\"\\s*:\\s*\"([0-9a-f\\-]+)\"\\s*,\\s*\"order_id\"\\s*:\\s*\"([0-9a-f\\-]+)\"");
    private static final Pattern ID_FIELD = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-f\\-]+)\"");
    private static final Pattern STATUS_FIELD = Pattern.compile("\"status\"\\s*:\\s*\"([A-Z_]+)\"");
    private static final Pattern RIDER_ID_FIELD = Pattern.compile("\"rider_id\"\\s*:\\s*\"([0-9a-f\\-]+)\"");

    public static void main(String[] args) throws Exception {
        String baseUrl = arg(args, "--base-url", "http://localhost:8080");
        int totalOrders = Integer.parseInt(arg(args, "--orders", "200"));
        int totalRiders = Integer.parseInt(arg(args, "--riders", "100"));
        int totalRestaurants = Integer.parseInt(arg(args, "--restaurants", "12"));
        int totalCustomers = Integer.parseInt(arg(args, "--customers", "40"));
        int capacity = Integer.parseInt(arg(args, "--capacity", "2"));
        long pingIntervalMs = Long.parseLong(arg(args, "--ping-interval-ms", "2000"));
        long timeoutSeconds = Long.parseLong(arg(args, "--timeout-seconds", "180"));
        String webhookSecret = arg(args, "--webhook-secret", "whsec_aiopen_r2_test");

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        long startedAt = System.currentTimeMillis();
        System.out.printf("Provisioning %d riders (cap=%d), %d restaurants, %d customers at %s...%n",
                totalRiders, capacity, totalRestaurants, totalCustomers, baseUrl);

        String actorsPayload = """
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "near": {"lat": %s, "lng": %s},
                  "rider_capacity": %d
                }
                """.formatted(totalRiders, totalRestaurants, totalCustomers, CITY_LAT, CITY_LNG, capacity);

        HttpResponse<String> actorsRes = post(client, baseUrl + "/api/eval/actors", null, actorsPayload, Map.of());
        if (actorsRes.statusCode() != 201) {
            throw new IllegalStateException("POST /api/eval/actors failed: " + actorsRes.statusCode() + " " + actorsRes.body());
        }

        List<Actor> riders = extractSectionActors(actorsRes.body(), "riders", true);
        List<Actor> restaurants = extractSectionActors(actorsRes.body(), "restaurants", false);
        List<Actor> customers = extractSectionActors(actorsRes.body(), "customers", false);

        System.out.printf("Provisioned actors: riders=%d, restaurants=%d, customers=%d%n",
                riders.size(), restaurants.size(), customers.size());

        // Shared telemetry counters
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicInteger ordersReady = new AtomicInteger();
        AtomicInteger offersAccepted = new AtomicInteger();
        AtomicInteger ordersDelivered = new AtomicInteger();
        AtomicInteger doubleAssignments = new AtomicInteger();
        AtomicInteger capacityViolations = new AtomicInteger();
        AtomicInteger sseEventsReceived = new AtomicInteger();
        AtomicInteger supportChecksPassed = new AtomicInteger();

        ConcurrentHashMap<String, String> orderToAssignedRider = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, String> orderToCustomerToken = new ConcurrentHashMap<>();
        Set<String> allOrderIds = ConcurrentHashMap.newKeySet();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // 1. Launch 100 moving rider threads
            List<Future<?>> riderFutures = new ArrayList<>();
            for (int i = 0; i < riders.size(); i++) {
                final Actor rider = riders.get(i);
                final int idx = i;
                riderFutures.add(pool.submit(() -> runRiderLoop(
                        client, baseUrl, rider, idx, capacity, pingIntervalMs,
                        running, orderToAssignedRider, offersAccepted, ordersDelivered,
                        doubleAssignments, capacityViolations
                )));
            }

            // Let riders send their initial location ping so Redis GEO is populated
            Thread.sleep(1500);

            // 2. Launch 200 orders in staggered waves
            System.out.printf("Launching %d orders...%n", totalOrders);
            List<Future<?>> orderFutures = new ArrayList<>();
            for (int i = 0; i < totalOrders; i++) {
                final int orderIdx = i;
                final Actor customer = customers.get(i % customers.size());
                final Actor restaurant = restaurants.get(i % restaurants.size());
                orderFutures.add(pool.submit(() -> {
                    try {
                        // Spread order creation smoothly across ~15 seconds
                        Thread.sleep(ThreadLocalRandom.current().nextLong(50, 15_000));
                        String orderId = createPayAcceptReady(client, baseUrl, customer, restaurant, webhookSecret);
                        allOrderIds.add(orderId);
                        orderToCustomerToken.put(orderId, customer.token());
                        ordersReady.incrementAndGet();

                        // Subscribe 5 sample orders to live SSE tracking
                        if (orderIdx < 5) {
                            pool.submit(() -> streamSse(client, baseUrl, orderId, customer.token(), sseEventsReceived));
                        }
                    } catch (Exception ex) {
                        System.err.println("Order " + orderIdx + " failed: " + ex.getMessage());
                    }
                }));
            }

            for (Future<?> f : orderFutures) {
                f.get();
            }

            // 3. Wait until all 200 orders are delivered or timeout reached
            long deadline = System.currentTimeMillis() + (timeoutSeconds * 1000L);
            while (ordersDelivered.get() < totalOrders && System.currentTimeMillis() < deadline) {
                System.out.printf("[progress] ready=%d/%d | accepted=%d | delivered=%d/%d | sseEvents=%d%n",
                        ordersReady.get(), totalOrders, offersAccepted.get(),
                        ordersDelivered.get(), totalOrders, sseEventsReceived.get());
                Thread.sleep(3000);
            }

            // 4. Sample 5 M7 AI support calls and verify grounded status matches GET /api/orders/:id
            int sampled = 0;
            for (String oid : allOrderIds) {
                if (sampled++ >= 5) {
                    break;
                }
                String cToken = orderToCustomerToken.get(oid);
                HttpResponse<String> orderRes = get(client, baseUrl + "/api/orders/" + oid, cToken);
                String realStatus = matchFirst(STATUS_FIELD, orderRes.body());

                HttpResponse<String> askRes = post(client, baseUrl + "/api/support/ask", cToken,
                        "{\"order_id\":\"" + oid + "\",\"question\":\"Where is my order and why is it late?\"}",
                        Map.of());
                String aiStatus = matchFirst(STATUS_FIELD, askRes.body());
                if (askRes.statusCode() == 200 && realStatus != null && realStatus.equals(aiStatus)) {
                    supportChecksPassed.incrementAndGet();
                }
            }

            running.set(false);
            for (Future<?> rf : riderFutures) {
                rf.cancel(true);
            }
        }

        // 5. Final server-side audit across all created orders
        int verifiedDelivered = 0;
        int verifiedAssigned = 0;
        for (String oid : allOrderIds) {
            String cToken = orderToCustomerToken.get(oid);
            HttpResponse<String> res = get(client, baseUrl + "/api/orders/" + oid, cToken);
            String st = matchFirst(STATUS_FIELD, res.body());
            if ("DELIVERED".equals(st)) {
                verifiedDelivered++;
            }
            if (matchFirst(RIDER_ID_FIELD, res.body()) != null) {
                verifiedAssigned++;
            }
        }

        long elapsedSec = Math.max(1, (System.currentTimeMillis() - startedAt) / 1000L);
        System.out.println("\n================ TOMATO LIVE G2 SIMULATION REPORT ================");
        System.out.printf("Duration:             %d seconds%n", elapsedSec);
        System.out.printf("Orders READY:         %d / %d%n", ordersReady.get(), totalOrders);
        System.out.printf("Orders Assigned:      %d / %d%n", verifiedAssigned, totalOrders);
        System.out.printf("Orders DELIVERED:     %d / %d%n", verifiedDelivered, totalOrders);
        System.out.printf("Double Assignments:   %d (expected 0)%n", doubleAssignments.get());
        System.out.printf("Capacity Violations:  %d (expected 0)%n", capacityViolations.get());
        System.out.printf("Sample SSE Events:    %d%n", sseEventsReceived.get());
        System.out.printf("AI Support Grounded:  %d / 5%n", supportChecksPassed.get());
        System.out.println("==================================================================");

        if (doubleAssignments.get() > 0 || capacityViolations.get() > 0 || verifiedDelivered < totalOrders) {
            System.exit(1);
        }
    }

    private static void runRiderLoop(
            HttpClient client,
            String baseUrl,
            Actor rider,
            int idx,
            int capacity,
            long pingIntervalMs,
            AtomicBoolean running,
            ConcurrentHashMap<String, String> orderToAssignedRider,
            AtomicInteger offersAccepted,
            AtomicInteger ordersDelivered,
            AtomicInteger doubleAssignments,
            AtomicInteger capacityViolations
    ) {
        double lat = CITY_LAT + ((idx % 10) - 5) * 0.0012;
        double lng = CITY_LNG + ((idx / 10) - 5) * 0.0012;
        // Tracks active orders -> ticks remaining until delivery
        Map<String, Integer> activeOrders = new ConcurrentHashMap<>();

        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                // Move rider slightly each tick (simulating live GPS movement)
                lat += ThreadLocalRandom.current().nextDouble(-0.0005, 0.0005);
                lng += ThreadLocalRandom.current().nextDouble(-0.0005, 0.0005);

                post(client, baseUrl + "/api/riders/" + rider.id() + "/location",
                        rider.token(), "{\"lat\":" + lat + ",\"lng\":" + lng + "}", Map.of());

                // Check for pending dispatch offers
                HttpResponse<String> offersRes = get(client, baseUrl + "/api/riders/" + rider.id() + "/offers", rider.token());
                if (offersRes.statusCode() == 200) {
                    for (Offer offer : extractOffers(offersRes.body())) {
                        HttpResponse<String> acc = post(
                                client,
                                baseUrl + "/api/riders/" + rider.id() + "/offers/" + offer.offerId() + "/accept",
                                rider.token(),
                                "{}",
                                Map.of()
                        );
                        if (acc.statusCode() == 200) {
                            offersAccepted.incrementAndGet();
                            String prev = orderToAssignedRider.putIfAbsent(offer.orderId(), rider.id());
                            if (prev != null && !prev.equals(rider.id())) {
                                doubleAssignments.incrementAndGet();
                            }
                            activeOrders.put(offer.orderId(), 2); // 1 tick to pickup, 1 tick to deliver
                            if (activeOrders.size() > capacity) {
                                capacityViolations.incrementAndGet();
                            }
                        }
                    }
                }

                // Advance active orders through PICKED_UP -> DELIVERED
                for (Map.Entry<String, Integer> entry : new ArrayList<>(activeOrders.entrySet())) {
                    String orderId = entry.getKey();
                    int stage = entry.getValue();
                    if (stage == 2) {
                        HttpResponse<String> r = post(client, baseUrl + "/api/orders/" + orderId + "/status",
                                rider.token(), "{\"status\":\"PICKED_UP\"}", Map.of());
                        if (r.statusCode() == 200) {
                            activeOrders.put(orderId, 1);
                        }
                    } else if (stage == 1) {
                        HttpResponse<String> r = post(client, baseUrl + "/api/orders/" + orderId + "/status",
                                rider.token(), "{\"status\":\"DELIVERED\"}", Map.of());
                        if (r.statusCode() == 200) {
                            activeOrders.remove(orderId);
                            ordersDelivered.incrementAndGet();
                        }
                    }
                }

                Thread.sleep(pingIntervalMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {
                // Retry on next ping cycle
            }
        }
    }

    private static String createPayAcceptReady(
            HttpClient client,
            String baseUrl,
            Actor customer,
            Actor restaurant,
            String webhookSecret
    ) throws Exception {
        double dropLat = CITY_LAT + ThreadLocalRandom.current().nextDouble(-0.015, 0.015);
        double dropLng = CITY_LNG + ThreadLocalRandom.current().nextDouble(-0.015, 0.015);

        String createBody = """
                {
                  "restaurant_id": "%s",
                  "total": 24.50,
                  "delivery_lat": %s,
                  "delivery_lng": %s
                }
                """.formatted(restaurant.id(), dropLat, dropLng);

        HttpResponse<String> createRes = post(
                client, baseUrl + "/api/orders", customer.token(), createBody,
                Map.of("Idempotency-Key", "sim-" + UUID.randomUUID()));
        if (createRes.statusCode() != 201 && createRes.statusCode() != 200) {
            throw new IllegalStateException("Create order failed: " + createRes.statusCode() + " " + createRes.body());
        }
        String orderId = matchFirst(ID_FIELD, createRes.body());

        String webhookBody = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":24.50}}
                """.formatted(UUID.randomUUID(), orderId).trim();
        String sig = sign(webhookSecret, webhookBody, Instant.now().getEpochSecond());

        HttpResponse<String> payRes = post(
                client, baseUrl + "/api/payments/webhook", null, webhookBody, Map.of("X-Signature", sig));
        if (payRes.statusCode() != 200) {
            throw new IllegalStateException("Payment webhook failed: " + payRes.statusCode());
        }

        HttpResponse<String> accRes = post(
                client, baseUrl + "/api/orders/" + orderId + "/status",
                restaurant.token(), "{\"status\":\"ACCEPTED\"}", Map.of());
        if (accRes.statusCode() != 200) {
            throw new IllegalStateException("ACCEPT failed: " + accRes.statusCode());
        }

        HttpResponse<String> readyRes = post(
                client, baseUrl + "/api/orders/" + orderId + "/status",
                restaurant.token(), "{\"status\":\"READY\"}", Map.of());
        if (readyRes.statusCode() != 200) {
            throw new IllegalStateException("READY failed: " + readyRes.statusCode());
        }

        return orderId;
    }

    private static void streamSse(
            HttpClient client,
            String baseUrl,
            String orderId,
            String token,
            AtomicInteger counter
    ) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/orders/" + orderId + "/track"))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "text/event-stream")
                    .GET()
                    .build();
            HttpResponse<InputStream> res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (res.statusCode() != 200) {
                return;
            }
            try (BufferedReader br = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("data:")) {
                        counter.incrementAndGet();
                    }
                }
            }
        } catch (Exception ignored) {
            // Stream ended
        }
    }

    private static HttpResponse<String> post(
            HttpClient client, String url, String bearerToken, String body, Map<String, String> extraHeaders
    ) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        extraHeaders.forEach(builder::header);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(HttpClient client, String url, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<Actor> extractSectionActors(String json, String key, boolean isRider) {
        int start = json.indexOf("\"" + key + "\"");
        if (start < 0) {
            return List.of();
        }
        int arrStart = json.indexOf('[', start);
        int arrEnd = json.indexOf(']', arrStart);
        if (arrStart < 0 || arrEnd < 0) {
            return List.of();
        }
        String slice = json.substring(arrStart, arrEnd + 1);
        Pattern pattern = isRider ? RIDER_PATTERN : ACTOR_PATTERN;
        Matcher m = pattern.matcher(slice);
        List<Actor> list = new ArrayList<>();
        while (m.find()) {
            list.add(new Actor(m.group(1), m.group(2)));
        }
        return list;
    }

    private static List<Offer> extractOffers(String json) {
        Matcher m = OFFER_PATTERN.matcher(json);
        List<Offer> offers = new ArrayList<>();
        while (m.find()) {
            offers.add(new Offer(m.group(1), m.group(2)));
        }
        return offers;
    }

    private static String matchFirst(Pattern pattern, String input) {
        if (input == null) {
            return null;
        }
        Matcher m = pattern.matcher(input);
        return m.find() ? m.group(1) : null;
    }

    private static String sign(String secret, String body, long ts) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((ts + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + ts + ",v1=" + HexFormat.of().formatHex(digest);
    }

    private static String arg(String[] args, String flag, String defaultValue) {
        for (int i = 0; i < args.length - 1; i++) {
            if (flag.equals(args[i])) {
                return args[i + 1];
            }
        }
        return defaultValue;
    }
}
