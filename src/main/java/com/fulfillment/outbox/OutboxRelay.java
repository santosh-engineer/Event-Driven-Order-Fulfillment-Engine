package com.fulfillment.outbox;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes due {@code outbox_events} rows to Redis Streams using
 * {@code FOR UPDATE SKIP LOCKED}. Business transactions never call Redis directly.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outboxRepository;
    private final StringRedisTemplate redisTemplate;
    private final TransactionTemplate tx;
    private final String streamKey;
    private final int batchSize;

    public OutboxRelay(
            OutboxRepository outboxRepository,
            StringRedisTemplate redisTemplate,
            TransactionTemplate tx,
            @Value("${app.redis.stream-key:fulfillment:jobs}") String streamKey,
            @Value("${app.outbox.batch-size:25}") int batchSize) {
        this.outboxRepository = outboxRepository;
        this.redisTemplate = redisTemplate;
        this.tx = tx;
        this.streamKey = streamKey;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-ms:1000}")
    public int publishDue() {
        try {
            Integer published = tx.execute(status -> {
                List<OutboxRepository.OutboxEventRecord> batch = outboxRepository.lockDueUnpublished(batchSize);
                if (batch.isEmpty()) {
                    return 0;
                }
                int count = 0;
                for (OutboxRepository.OutboxEventRecord event : batch) {
                    RecordId id = redisTemplate.opsForStream().add(
                        StreamRecords.string(Map.of("jobId", event.jobId().toString()))
                            .withStreamKey(streamKey)
                    );
                    if (id == null) {
                        throw new IllegalStateException("Redis XADD returned null RecordId for outbox " + event.id());
                    }
                    outboxRepository.markPublished(event.id());
                    count++;
                }
                return count;
            });
            return published != null ? published : 0;
        } catch (RuntimeException ex) {
            // Redis unavailable: transaction rolls back so published_at stays NULL and relay retries later.
            Throwable root = ex;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            log.warn("Outbox relay publish failed (will retry): {}: {}",
                root.getClass().getSimpleName(), root.getMessage());
            return 0;
        }
    }

    @Scheduled(cron = "${app.outbox.cleanup-cron:0 30 3 * * *}")
    public int cleanupOldPublishedRows() {
        int deleted = outboxRepository.deletePublishedOlderThan(7);
        if (deleted > 0) {
            log.info("Deleted {} published outbox rows older than 7 days", deleted);
        }
        return deleted;
    }
}
