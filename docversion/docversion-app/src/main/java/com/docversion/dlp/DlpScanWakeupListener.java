package com.docversion.dlp;

import com.docversion.ai.ModuleSettings;
import com.docversion.event.VersionEvents;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Starts a committed version's FULL scan promptly without blocking the upload response.
 * The scheduled DLP poll remains responsible for missed wake-ups and retries.
 */
@Component
@ConditionalOnProperty(name = "docversion.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class DlpScanWakeupListener {
    private static final Logger log = LoggerFactory.getLogger(DlpScanWakeupListener.class);
    private static final int QUEUE_CAPACITY = 256;

    private final DlpScanWorker worker;
    private final ModuleSettings modules;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            task -> {
                Thread thread = new Thread(task, "dlp-full-wakeup");
                thread.setDaemon(true);
                return thread;
            });

    public DlpScanWakeupListener(DlpScanWorker worker, ModuleSettings modules) {
        this.worker = worker;
        this.modules = modules;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCreated(VersionEvents.VersionCreated event) {
        enqueue(event.versionId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onUpdated(VersionEvents.VersionUpdated event) {
        enqueue(event.toVersionId());
    }

    private void enqueue(String versionId) {
        if (!modules.inspectionEnabled()) return;
        try {
            executor.execute(() -> {
                try {
                    worker.runPendingFullVersion(versionId);
                } catch (Throwable failure) {
                    // The scan stays PENDING or PROCESSING and the scheduled poll can recover it.
                    log.error("DLP immediate FULL scan failed: version={}", versionId, failure);
                }
            });
        } catch (RejectedExecutionException full) {
            // A bounded executor must never turn a successful version commit into an API failure.
            log.warn("DLP immediate FULL scan queue unavailable; periodic poll will recover version={}", versionId);
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }
}
