package com.docversion.dlp;

import com.docversion.ai.ModuleSettings;
import com.docversion.mapper.DlpScanMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Repairs missing FULL jobs for retained versions. The scheduled repair is off by
 * default because deployments may share a database without sharing object storage.
 * An operator must first ensure this instance can read every version it will queue.
 */
@Component
public class DlpScanReconciler {
    private static final Logger log = LoggerFactory.getLogger(DlpScanReconciler.class);

    private final DlpScanMapper scans;
    private final ModuleSettings modules;
    private final boolean enabled;
    private final int batchSize;
    private String afterVersionId = "";

    public DlpScanReconciler(DlpScanMapper scans,
                             ModuleSettings modules,
                             @Value("${docversion.dlp.reconcile.enabled:false}") boolean enabled,
                             @Value("${docversion.dlp.reconcile.batch-size:100}") int batchSize) {
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("docversion.dlp.reconcile.batch-size must be 1..1000");
        }
        this.scans = scans;
        this.modules = modules;
        this.enabled = enabled;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${docversion.dlp.reconcile.fixed-delay-ms:60000}",
            initialDelayString = "${docversion.dlp.reconcile.initial-delay-ms:120000}")
    public void reconcileScheduled() {
        if (!enabled || !modules.inspectionEnabled()) return;
        try {
            int inserted = reconcileOnce(batchSize);
            long missing = countMissingFull();
            logCoverage(inserted, missing);
        } catch (RuntimeException e) {
            // Leave the cursor at the last successfully inserted version. A later
            // period can continue; no existing completed or failed row is changed.
            log.warn("[DLP FULL 대조] 작업 등록 실패: {}", e.toString(), e);
        }
    }

    /** Read-only coverage count, including previous retained versions. */
    public long countMissingFull() {
        return scans.countMissingFull();
    }

    /**
     * Inserts at most {@code limit} missing FULL jobs. A duplicate can be produced
     * by another reconciler or a concurrent version writer; only that race is
     * ignored. Other database failures propagate for retry and visibility.
     */
    public synchronized int reconcileOnce(int limit) {
        if (!modules.inspectionEnabled()) return 0;
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("limit must be 1..1000");

        List<Map<String, Object>> missing = scans.selectMissingFullAfter(afterVersionId, limit);
        if (missing.isEmpty() && !afterVersionId.isEmpty()) {
            afterVersionId = "";
            missing = scans.selectMissingFullAfter(afterVersionId, limit);
        }

        int inserted = 0;
        long now = Instant.now().getEpochSecond();
        for (Map<String, Object> row : missing) {
            String fileId = (String) row.get("fileId");
            String versionId = (String) row.get("versionId");
            try {
                inserted += scans.insertRequired(fileId, versionId, "FULL", now);
            } catch (DuplicateKeyException concurrentInsert) {
                // Ignore only a concurrent insert for this same version and scope.
                Map<String, Object> existing = scans.findByVersionAndScope(versionId, "FULL");
                if (existing == null || !fileId.equals(existing.get("fileId"))) {
                    throw concurrentInsert;
                }
                log.debug("Concurrent FULL job registration won for version={}", versionId);
            }
            afterVersionId = versionId;
        }
        if (missing.size() < limit) afterVersionId = "";
        return inserted;
    }

    private void logCoverage(int inserted, long missing) {
        long totalJobs = 0, queued = 0, processing = 0, completed = 0, undetermined = 0, failed = 0;
        for (Map<String, Object> row : scans.countFullByState()) {
            long count = ((Number) row.get("total")).longValue();
            totalJobs += count;
            String status = (String) row.get("status");
            if ("PENDING".equals(status)) queued += count;
            else if ("PROCESSING".equals(status)) processing += count;
            else if ("FAILED".equals(status)) failed += count;
            else if ("COMPLETED".equals(status)) {
                completed += count;
                if ("UNDETERMINED".equals(row.get("verdict"))) undetermined += count;
            }
        }
        long retained = missing + totalJobs;
        log.info("[DLP FULL 대조] 보존 버전={} 작업 없음={} 신규 작업={} 대기={} 처리 중={} 완료={} 판정 불가={} 실패={}",
                retained, missing, inserted, queued, processing, completed, undetermined, failed);
    }
}
