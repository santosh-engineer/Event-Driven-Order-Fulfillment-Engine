package com.fulfillment.worker;

import com.fulfillment.domain.ConflictException;
import com.fulfillment.domain.ResourceNotFoundException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Protected admin endpoints for inspecting and retrying dead jobs (Basic Auth).
 */
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    private final JobRepository jobRepository;
    private final TransactionTemplate tx;

    public JobController(JobRepository jobRepository, TransactionTemplate tx) {
        this.jobRepository = jobRepository;
        this.tx = tx;
    }

    @GetMapping
    public List<JobRecord> listJobs(
            @RequestParam(required = false) JobRecord.JobStatus status,
            @RequestParam(defaultValue = "50") int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 200);
        return jobRepository.findByStatus(status, safeLimit);
    }

    @PostMapping("/{id}/retry")
    public ResponseEntity<?> retryDeadJob(@PathVariable UUID id) {
        JobRecord existing = jobRepository.findById(id)
            .orElseThrow(() -> new ResourceNotFoundException("Job not found: " + id));
        if (existing.status() != JobRecord.JobStatus.DEAD) {
            throw new ConflictException(
                "Only DEAD jobs can be retried; job " + id + " is currently " + existing.status()
            );
        }
        Boolean queued = tx.execute(status -> jobRepository.retryDeadJob(id));
        if (!Boolean.TRUE.equals(queued)) {
            throw new ConflictException("Job " + id + " is no longer DEAD");
        }
        return ResponseEntity.accepted().body(Map.of("jobId", id.toString(), "status", "PENDING"));
    }
}
