package com.iflytek.skillhub.githubsync;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface RegistrySyncTaskRepository {
    /** Capability a worker must advertise before it may claim REGISTRY_SYNC tasks. */
    String CAPABILITY = "registry-sync/v1";

    Optional<RegistrySyncTask> claim(GithubSyncTaskKind kind, String workerId, String leaseTokenHash,
                                     Instant now, Instant expiresAt, String[] capabilities);

    Optional<Instant> renew(UUID taskId, long leaseGeneration, Instant now, Instant expiresAt);

    /** @return whether the live lease accepted the new cursor page */
    boolean updateCursor(UUID taskId, long leaseGeneration, int cursorPage);

    /**
     * Finishes a batch: {@code complete} terminalizes the task, otherwise the task returns to
     * RETRY_WAIT claimable immediately for a resume from its cursor.
     *
     * @return whether the live lease accepted the completion
     */
    boolean complete(UUID taskId, long leaseGeneration, int lastPage, boolean complete);

    /** @return the persisted retry time, or empty when the lease was stale */
    Optional<Instant> fail(UUID taskId, long leaseGeneration, String reason, Instant retryAt);

    int countInProgress(long sourceId);

    /** @return the registry source a task row belongs to, for addressing the skill baseline */
    Optional<Long> findSourceIdByTask(UUID taskId);
}
