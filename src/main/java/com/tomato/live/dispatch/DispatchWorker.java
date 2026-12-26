package com.tomato.live.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class DispatchWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private static final int WORKER_COUNT = 4;

    private final DispatchQueueService queueService;
    private final DispatchService dispatchService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService executor;

    public DispatchWorker(DispatchQueueService queueService, DispatchService dispatchService) {
        this.queueService = queueService;
        this.dispatchService = dispatchService;
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        for (int i = 0; i < WORKER_COUNT; i++) {
            final int workerId = i + 1;
            executor.submit(() -> runLoop(workerId));
        }
        log.info("Started {} async dispatch workers (Lettuce BRPOP)", WORKER_COUNT);
    }

    private void runLoop(int workerId) {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                UUID orderId = queueService.pollNext(1, TimeUnit.SECONDS);
                if (orderId != null) {
                    dispatchService.processDispatch(orderId);
                }
            } catch (DataAccessException ex) {
                if (!running.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                log.warn("Dispatch worker {} Redis poll error: {}", workerId, ex.getMessage());
                sleepBriefly();
            } catch (Exception ex) {
                if (running.get()) {
                    log.error("Dispatch worker {} error while processing order", workerId, ex);
                }
            }
        }
    }

    private void sleepBriefly() {
        try {
            Thread.sleep(250);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }
}
