package com.tomato.live.tracking;

import jakarta.annotation.PreDestroy;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class TrackingEmitterRegistry {

    private static final long EMITTER_TIMEOUT_MILLIS = 30 * 60 * 1000L; // 30 minutes

    private static final class ManagedEmitter {
        private final SseEmitter emitter;
        private final ReentrantLock lock = new ReentrantLock();

        private ManagedEmitter(SseEmitter emitter) {
            this.emitter = emitter;
        }
    }

    private final Map<UUID, Set<ManagedEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final ExecutorService heartbeatExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public SseEmitter createAndRegister(UUID orderId, String initialEventType, String initialJson, boolean terminal) {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MILLIS);
        ManagedEmitter managed = new ManagedEmitter(emitter);

        if (terminal) {
            sendSafely(orderId, managed, initialEventType, initialJson, true);
            return emitter;
        }

        emittersByOrder.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(managed);

        Runnable cleanup = () -> remove(orderId, managed);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            completeSafely(managed);
        });
        emitter.onError(ex -> cleanup.run());

        sendSafely(orderId, managed, initialEventType, initialJson, false);
        return emitter;
    }

    public void broadcast(UUID orderId, String eventType, String jsonPayload, boolean terminal) {
        Set<ManagedEmitter> subscribers = emittersByOrder.get(orderId);
        if (subscribers == null || subscribers.isEmpty()) {
            return;
        }

        for (ManagedEmitter managed : subscribers) {
            sendSafely(orderId, managed, eventType, jsonPayload, terminal);
        }
    }

    @Scheduled(fixedRate = 15_000)
    public void sendHeartbeats() {
        for (Map.Entry<UUID, Set<ManagedEmitter>> entry : emittersByOrder.entrySet()) {
            UUID orderId = entry.getKey();
            for (ManagedEmitter managed : entry.getValue()) {
                heartbeatExecutor.execute(() -> sendHeartbeat(orderId, managed));
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeatExecutor.shutdownNow();
    }

    private void sendHeartbeat(UUID orderId, ManagedEmitter managed) {
        // Skip keepalive if a live tracking event currently holds the emitter lock
        if (!managed.lock.tryLock()) {
            return;
        }
        try {
            managed.emitter.send(SseEmitter.event().comment("keepalive"));
        } catch (IOException | IllegalStateException ex) {
            remove(orderId, managed);
        } finally {
            managed.lock.unlock();
        }
    }

    private void sendSafely(
            UUID orderId,
            ManagedEmitter managed,
            String eventType,
            String jsonPayload,
            boolean completeAfter
    ) {
        managed.lock.lock();
        try {
            managed.emitter.send(SseEmitter.event()
                    .name(eventType)
                    .data(jsonPayload, MediaType.APPLICATION_JSON));
            if (completeAfter) {
                remove(orderId, managed);
                managed.emitter.complete();
            }
        } catch (IOException | IllegalStateException ex) {
            remove(orderId, managed);
        } finally {
            managed.lock.unlock();
        }
    }

    private void completeSafely(ManagedEmitter managed) {
        managed.lock.lock();
        try {
            managed.emitter.complete();
        } catch (IllegalStateException ignored) {
            // Already completed
        } finally {
            managed.lock.unlock();
        }
    }

    private void remove(UUID orderId, ManagedEmitter managed) {
        emittersByOrder.computeIfPresent(orderId, (id, set) -> {
            set.remove(managed);
            return set.isEmpty() ? null : set;
        });
    }
}
