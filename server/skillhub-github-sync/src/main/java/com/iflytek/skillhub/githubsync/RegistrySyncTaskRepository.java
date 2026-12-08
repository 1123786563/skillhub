package com.iflytek.skillhub.githubsync;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface RegistrySyncTaskRepository {
    /** Capability a worker must advertise before it may claim REGISTRY_SYNC tasks. */
    String CAPABILITY = "registry-sync/v1";

    Optional<RegistrySyncTask> claim(GithubSyncTaskKind kind, String workerId, String leaseTokenHash,
                                     Instant now, Instant expiresAt, String[] capabilities);

    Optional<Instant> renew(UUID taskId, long leaseGeneration, String leaseTokenHash,
                            Instant now, Instant expiresAt);

    /** @return whether a live lease matches this proof; read-only guard for non-mutating endpoints */
    boolean verifyLease(UUID taskId, long leaseGeneration, String leaseTokenHash, Instant now);

    /** @return whether the live lease accepted the new cursor page */
    boolean updateCursor(UUID taskId, long leaseGeneration, String leaseTokenHash,
                         int cursorPage, Instant now);

    /**
     * Finishes a batch: {@code complete} terminalizes the task, otherwise the task returns to
     * RETRY_WAIT gated by {@code retryAt} (never null on an incomplete batch, or the task would
     * be re-claimed in a hot loop).
     *
     * @return whether the live lease accepted the completion
     */
    boolean complete(UUID taskId, long leaseGeneration, String leaseTokenHash, int lastPage,
                     boolean complete, Instant retryAt, Instant now);

    /** @return the persisted retry time, or empty when the lease was stale */
    Optional<Instant> fail(UUID taskId, long leaseGeneration, String leaseTokenHash,
                           String reason, Instant retryAt, Instant now);

    int countInProgress(long sourceId);

    /** Inserts one PENDING page-range batch of a scan round. */
    void insertBatch(long sourceId, int pageFrom, int pageTo, int pageSize);

    /** @return the previous round's page coverage and start time; zero/null when none exists */
    RoundSnapshot lastRoundSnapshot(long sourceId);

    record RoundSnapshot(int totalPages, Instant startedAt) {}

    /** @return the registry source a task row belongs to, for addressing the skill baseline */
    Optional<Long> findSourceIdByTask(UUID taskId);

    /**
     * Admits one package of a registry batch into the shared delivery ledger. Sentinel
     * coordinates: repository_id = registry source id, namespace = the skillhub-cn catalog.
     *
     * @return ADMITTED (new or replayed), LEASE_STALE, or BACKPRESSURE_ACTIVE on platform pause
     */
    GithubPackageAdmissionResult admitPackage(UUID taskId, long leaseGeneration, String leaseTokenHash,
                                              String commitSha, String skillPath, Instant now);
}
