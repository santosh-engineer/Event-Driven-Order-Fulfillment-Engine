package com.fulfillment.worker;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polls Redis Streams using consumer groups, claims jobs conditionally in
 * PostgreSQL before running external work, and acknowledges delivered messages.
 */
@Component
public class JobWorker {

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    private final StringRedisTemplate redisTemplate;
    private final JobExecutor jobExecutor;
    private final String streamKey;
    private final String groupName;
    private final String consumerName;
    private final int batchSize;
    private final long blockMs;
    private volatile boolean groupInitialized = false;

    public JobWorker(
            StringRedisTemplate redisTemplate,
            JobExecutor jobExecutor,
            @Value("${app.redis.stream-key:fulfillment:jobs}") String streamKey,
            @Value("${app.redis.consumer-group:fulfillment-workers}") String groupName,
            @Value("${app.redis.consumer-name:worker-1}") String consumerName,
            @Value("${app.worker.batch-size:10}") int batchSize,
            @Value("${app.worker.stream-block-ms:1000}") long blockMs) {
        this.redisTemplate = redisTemplate;
        this.jobExecutor = jobExecutor;
        this.streamKey = streamKey;
        this.groupName = groupName;
        this.consumerName = consumerName + "-" + UUID.randomUUID().toString().substring(0, 6);
        this.batchSize = batchSize;
        this.blockMs = blockMs;
    }

    @Scheduled(fixedDelayString = "${app.worker.poll-ms:500}")
    public int pollOnce() {
        try {
            ensureConsumerGroup();
            List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream().read(
                Consumer.from(groupName, consumerName),
                StreamReadOptions.empty().count(batchSize).block(Duration.ofMillis(blockMs)),
                StreamOffset.create(streamKey, ReadOffset.lastConsumed())
            );
            if (records == null || records.isEmpty()) {
                return 0;
            }
            int processed = 0;
            for (MapRecord<String, Object, Object> record : records) {
                Object rawJobId = record.getValue().get("jobId");
                if (rawJobId != null) {
                    try {
                        UUID jobId = UUID.fromString(rawJobId.toString());
                        // Always claim in Postgres before doing anything, then ACK.
                        jobExecutor.tryClaimAndExecute(jobId);
                        processed++;
                    } catch (IllegalArgumentException badId) {
                        log.warn("Ignoring malformed jobId in stream message {}: {}", record.getId(), rawJobId);
                    }
                }
                redisTemplate.opsForStream().acknowledge(streamKey, groupName, record.getId());
            }
            return processed;
        } catch (RuntimeException ex) {
            groupInitialized = false;
            log.warn("Redis stream worker poll error (will retry): {}", rootCauseMessage(ex));
            return 0;
        }
    }

    private void ensureConsumerGroup() {
        if (groupInitialized) {
            return;
        }
        try {
            redisTemplate.execute((org.springframework.data.redis.connection.RedisConnection conn) -> {
                conn.streamCommands().xGroupCreate(
                    streamKey.getBytes(StandardCharsets.UTF_8),
                    groupName,
                    ReadOffset.from("0-0"),
                    true
                );
                return null;
            });
            groupInitialized = true;
        } catch (RuntimeException ex) {
            if (hasMessageInCauseChain(ex, "BUSYGROUP")) {
                groupInitialized = true;
            } else {
                throw ex;
            }
        }
    }

    private static boolean hasMessageInCauseChain(Throwable ex, String needle) {
        Throwable current = ex;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(needle)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String rootCauseMessage(Throwable ex) {
        Throwable current = ex;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        String msg = current.getMessage();
        return (msg != null && !msg.isBlank()) ? current.getClass().getSimpleName() + ": " + msg : ex.getMessage();
    }
}
