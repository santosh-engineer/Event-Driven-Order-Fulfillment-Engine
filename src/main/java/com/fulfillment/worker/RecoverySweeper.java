package com.fulfillment.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Recovers jobs whose worker lease expired and re-enqueues overdue {@code PENDING}
 * jobs that have no unpublished outbox row.
 */
@Component
public class RecoverySweeper {

    private static final Logger log = LoggerFactory.getLogger(RecoverySweeper.class);

    private final JobRepository jobRepository;
    private final TransactionTemplate tx;
    private final int maxAttempts;
    private final int batchSize;
    private final int orphanMinAgeSeconds;

    public RecoverySweeper(
            JobRepository jobRepository,
            TransactionTemplate tx,
            @Value("${app.worker.max-attempts:5}") int maxAttempts,
            @Value("${app.worker.recovery-batch-size:25}") int batchSize,
            @Value("${app.worker.orphan-min-age-seconds:30}") int orphanMinAgeSeconds) {
        this.jobRepository = jobRepository;
        this.tx = tx;
        this.maxAttempts = maxAttempts;
        this.batchSize = batchSize;
        this.orphanMinAgeSeconds = orphanMinAgeSeconds;
    }

    @Scheduled(fixedDelayString = "${app.worker.recovery-sweep-ms:15000}")
    public int recover() {
        Integer recovered = tx.execute(status -> {
            int leases = jobRepository.reclaimExpiredLeases(maxAttempts, batchSize);
            int orphans = jobRepository.reenqueOrphanedPendingJobs(orphanMinAgeSeconds, batchSize);
            return leases + orphans;
        });
        int total = recovered != null ? recovered : 0;
        if (total > 0) {
            log.info("Recovery sweeper reclaimed/re-enqueued {} job(s)", total);
        }
        return total;
    }
}
