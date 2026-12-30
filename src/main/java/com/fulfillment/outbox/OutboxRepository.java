package com.fulfillment.outbox;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxRepository {

    private final JdbcClient jdbcClient;

    public OutboxRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(UUID jobId, Instant availableAt) {
        jdbcClient.sql("""
                INSERT INTO outbox_events (job_id, available_at)
                VALUES (:jobId, :availableAt)
                """)
            .param("jobId", jobId)
            .param("availableAt", Timestamp.from(availableAt))
            .update();
    }

    /**
     * Locks up to {@code batchSize} due unpublished outbox rows using {@code FOR UPDATE SKIP LOCKED}.
     */
    public List<OutboxEventRecord> lockDueUnpublished(int batchSize) {
        return jdbcClient.sql("""
                SELECT id, job_id, available_at, published_at, created_at
                FROM outbox_events
                WHERE published_at IS NULL
                  AND available_at <= NOW()
                ORDER BY available_at ASC, id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
                """)
            .param("batchSize", batchSize)
            .query((rs, rowNum) -> {
                Timestamp pub = rs.getTimestamp("published_at");
                return new OutboxEventRecord(
                    rs.getLong("id"),
                    rs.getObject("job_id", UUID.class),
                    rs.getTimestamp("available_at").toInstant(),
                    pub != null ? pub.toInstant() : null,
                    rs.getTimestamp("created_at").toInstant()
                );
            })
            .list();
    }

    public void markPublished(long id) {
        jdbcClient.sql("""
                UPDATE outbox_events
                SET published_at = NOW()
                WHERE id = :id
                """)
            .param("id", id)
            .update();
    }

    public int deletePublishedOlderThan(int days) {
        return jdbcClient.sql("""
                DELETE FROM outbox_events
                WHERE published_at IS NOT NULL
                  AND published_at < NOW() - make_interval(days => :days)
                """)
            .param("days", days)
            .update();
    }

    public record OutboxEventRecord(
        long id,
        UUID jobId,
        Instant availableAt,
        Instant publishedAt,
        Instant createdAt
    ) {}
}
