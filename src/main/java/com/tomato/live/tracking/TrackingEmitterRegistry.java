package com.tomato.live.tracking;

import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class TrackingEmitterRegistry {

    private static final long EMITTER_TIMEOUT_MILLIS = 30 * 60 * 1000L; // 30 minutes

    private final Map<UUID, Set<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();

    public SseEmitter createAndRegister(UUID orderId, String initialEventType, String initialJson, boolean terminal) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MILLIS);

        if (terminal) {
            sendSafely(orderId, emitter, initialEventType, initialJson, true);
            return emitter;
        }

        emittersByOrder.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(emitter);

        Runnable cleanup = () -> remove(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());

        sendSafely(orderId, emitter, initialEventType, initialJson, false);
        return emitter;
    }

    public void broadcast(UUID orderId, String eventType, String jsonPayload, boolean terminal) {
        Set<SseEmitter> subscribers = emittersByOrder.get(orderId);
        if (subscribers == null || subscribers.isEmpty()) {
            return;
        }

        for (SseEmitter emitter : subscribers) {
            sendSafely(orderId, emitter, eventType, jsonPayload, terminal);
        }
    }

    @Scheduled(fixedRate = 15_000)
    public void sendHeartbeats() {
        for (Map.Entry<UUID, Set<SseEmitter>> entry : emittersByOrder.entrySet()) {
            UUID orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                synchronized (emitter) {
                    try {
                        emitter.send(SseEmitter.event().comment("keepalive"));
                    } catch (IOException | IllegalStateException ex) {
                        remove(orderId, emitter);
                    }
                }
            }
        }
    }

    private void sendSafely(UUID orderId, SseEmitter emitter, String eventType, String jsonPayload, boolean completeAfter) {
        synchronized (emitter) {
            try {
                emitter.send(SseEmitter.event()
                        .name(eventType)
                        .data(jsonPayload, MediaType.APPLICATION_JSON));
                if (completeAfter) {
                    remove(orderId, emitter);
                    emitter.complete();
                }
            } catch (IOException | IllegalStateException ex) {
                remove(orderId, emitter);
            }
        }
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        emittersByOrder.computeIfPresent(orderId, (id, set) -> {
            set.remove(emitter);
            return set.isEmpty() ? null : set;
        });
    }
}
