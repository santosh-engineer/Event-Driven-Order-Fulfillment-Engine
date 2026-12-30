package com.fulfillment.worker;

import com.fulfillment.outbox.OutboxRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class JobRepository {

    private final JdbcClient jdbcClient;
    private final OutboxRepository outboxRepository;

    public JobRepository(JdbcClient jdbcClient, OutboxRepository outboxRepository) {
        this.jdbcClient = jdbcClient;
        this.outboxRepository = outboxRepository;
    }

    /**
     * Inserts a job (idempotent per {@code (order_id, job_type)}) and enqueues
     * an outbox row inside the caller's active database transaction.
     */
    public Optional<UUID> enqueueJobWithOutbox(UUID orderId, JobRecord.JobType jobType) {
        UUID jobId = UUID.randomUUID();
        int inserted = jdbcClient.sql("""
                INSERT INTO jobs (id, order_id, job_type, status, attempts, next_run_at)
                VALUES (:id, :orderId, :jobType, 'PENDING', 0, NOW())
                ON CONFLICT (order_id, job_type) DO NOTHING
                """)
            .param("id", jobId)
            .param("orderId", orderId)
            .param("jobType", jobType.name())
            .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        outboxRepository.insert(jobId, Instant.now());
        return Optional.of(jobId);
    }

    public Optional<JobRecord> findById(UUID jobId) {
        return jdbcClient.sql("""
                SELECT id, order_id, job_type, status, attempts, next_run_at, lease_until,
                       last_error, created_at, updated_at
                FROM jobs
                WHERE id = :id
                """)
            .param("id", jobId)
            .query(this::mapJob)
            .optional();
    }

    public List<JobRecord> findByStatus(JobRecord.JobStatus status, int limit) {
        if (status != null) {
            return jdbcClient.sql("""
                    SELECT id, order_id, job_type, status, attempts, next_run_at, lease_until,
                           last_error, created_at, updated_at
                    FROM jobs
                    WHERE status = :status
                    ORDER BY updated_at DESC
                    LIMIT :limit
                    """)
                .param("status", status.name())
                .param("limit", limit)
                .query(this::mapJob)
                .list();
        }
        return jdbcClient.sql("""
                SELECT id, order_id, job_type, status, attempts, next_run_at, lease_until,
                       last_error, created_at, updated_at
                FROM jobs
                ORDER BY updated_at DESC
                LIMIT :limit
                """)
            .param("limit", limit)
            .query(this::mapJob)
            .list();
    }

    /**
     * Atomically claims a due {@code PENDING} job before doing any external work.
     * Returns the updated job record (with incremented {@code attempts}) if claimed.
     */
    public Optional<JobRecord> claimForExecution(UUID jobId, Instant leaseUntil) {
        return jdbcClient.sql("""
                UPDATE jobs
                SET status = 'RUNNING',
                    attempts = attempts + 1,
                    lease_until = :leaseUntil,
                    updated_at = NOW()
                WHERE id = :id
                  AND status = 'PENDING'
                  AND next_run_at <= NOW()
                RETURNING id, order_id, job_type, status, attempts, next_run_at, lease_until,
                          last_error, created_at, updated_at
                """)
            .param("id", jobId)
            .param("leaseUntil", Timestamp.from(leaseUntil))
            .query(this::mapJob)
            .optional();
    }

    public boolean markSucceededIfAttemptMatches(UUID jobId, int claimedAttempt) {
        int updated = jdbcClient.sql("""
                UPDATE jobs
                SET status = 'SUCCEEDED',
                    lease_until = NULL,
                    last_error = NULL,
                    updated_at = NOW()
                WHERE id = :id
                  AND status = 'RUNNING'
                  AND attempts = :attempts
                """)
            .param("id", jobId)
            .param("attempts", claimedAttempt)
            .update();
        return updated == 1;
    }

    public boolean markRetryOrDeadIfAttemptMatches(
            UUID jobId,
            int claimedAttempt,
            int maxAttempts,
            Instant nextRunAt,
            String error) {
        boolean isDead = claimedAttempt >= maxAttempts;
        String newStatus = isDead ? JobRecord.JobStatus.DEAD.name() : JobRecord.JobStatus.PENDING.name();
        int updated = jdbcClient.sql("""
                UPDATE jobs
                SET status = :newStatus,
                    next_run_at = :nextRunAt,
                    lease_until = NULL,
                    last_error = :lastError,
                    updated_at = NOW()
                WHERE id = :id
                  AND status = 'RUNNING'
                  AND attempts = :attempts
                """)
            .param("id", jobId)
            .param("newStatus", newStatus)
            .param("nextRunAt", Timestamp.from(nextRunAt))
            .param("lastError", error)
            .param("attempts", claimedAttempt)
            .update();
        if (updated == 1 && !isDead) {
            outboxRepository.insert(jobId, nextRunAt);
        }
        return updated == 1;
    }

    /**
     * Reclaims jobs whose worker lease expired ({@code RUNNING} and {@code lease_until < NOW()})
     * back to {@code PENDING} (or {@code DEAD} if max attempts reached) and schedules an outbox row.
     */
    public int reclaimExpiredLeases(int maxAttempts, int batchSize) {
        List<JobRecord> expired = jdbcClient.sql("""
                SELECT id, order_id, job_type, status, attempts, next_run_at, lease_until,
                       last_error, created_at, updated_at
                FROM jobs
                WHERE status = 'RUNNING'
                  AND lease_until IS NOT NULL
                  AND lease_until <= NOW()
                ORDER BY lease_until ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
                """)
            .param("batchSize", batchSize)
            .query(this::mapJob)
            .list();

        int reclaimed = 0;
        for (JobRecord job : expired) {
            boolean isDead = job.attempts() >= maxAttempts;
            String newStatus = isDead ? JobRecord.JobStatus.DEAD.name() : JobRecord.JobStatus.PENDING.name();
            jdbcClient.sql("""
                    UPDATE jobs
                    SET status = :newStatus,
                        next_run_at = NOW(),
                        lease_until = NULL,
                        last_error = 'Worker lease expired; reclaimed by sweeper',
                        updated_at = NOW()
                    WHERE id = :id
                      AND status = 'RUNNING'
                      AND attempts = :attempts
                    """)
                .param("id", job.id())
                .param("newStatus", newStatus)
                .param("attempts", job.attempts())
                .update();
            if (!isDead) {
                outboxRepository.insert(job.id(), Instant.now());
            }
            reclaimed++;
        }
        return reclaimed;
    }

    /**
     * Re-enqueues overdue {@code PENDING} jobs that have no unpublished outbox row
     * (e.g., if a stream message was lost after the outbox relay crashed or trimmed).
     */
    public int reenqueOrphanedPendingJobs(int minAgeSeconds, int batchSize) {
        List<UUID> orphaned = jdbcClient.sql("""
                SELECT j.id
                FROM jobs j
                WHERE j.status = 'PENDING'
                  AND j.next_run_at <= NOW() - make_interval(secs => :minAgeSeconds)
                  AND NOT EXISTS (
                      SELECT 1 FROM outbox_events o
                      WHERE o.job_id = j.id
                        AND o.published_at IS NULL
                  )
                ORDER BY j.next_run_at ASC
                LIMIT :batchSize
                FOR UPDATE OF j SKIP LOCKED
                """)
            .param("minAgeSeconds", minAgeSeconds)
            .param("batchSize", batchSize)
            .query(UUID.class)
            .list();

        for (UUID jobId : orphaned) {
            outboxRepository.insert(jobId, Instant.now());
        }
        return orphaned.size();
    }

    /**
     * Resets a {@code DEAD} job back to {@code PENDING} with {@code attempts = 0}
     * and inserts a fresh outbox row in the same transaction.
     */
    public boolean retryDeadJob(UUID jobId) {
        int updated = jdbcClient.sql("""
                UPDATE jobs
                SET status = 'PENDING',
                    attempts = 0,
                    next_run_at = NOW(),
                    lease_until = NULL,
                    last_error = NULL,
                    updated_at = NOW()
                WHERE id = :id
                  AND status = 'DEAD'
                """)
            .param("id", jobId)
            .update();
        if (updated == 1) {
            outboxRepository.insert(jobId, Instant.now());
            return true;
        }
        return false;
    }

    private JobRecord mapJob(ResultSet rs, int rowNum) throws SQLException {
        Timestamp lease = rs.getTimestamp("lease_until");
        return new JobRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("order_id", UUID.class),
            JobRecord.JobType.valueOf(rs.getString("job_type")),
            JobRecord.JobStatus.valueOf(rs.getString("status")),
            rs.getInt("attempts"),
            rs.getTimestamp("next_run_at").toInstant(),
            lease != null ? lease.toInstant() : null,
            rs.getString("last_error"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at").toInstant()
        );
    }
}
