package com.iflytek.skillhub.githubsync;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Lease lifecycle for REGISTRY_SYNC scan batches. Mirrors {@link GithubSyncLeaseService}: the
 * proof is validated here (shape plus SHA-256 token hash) and the repositories match the hash
 * inside the mutating statements. Registry scans need no GitHub credential.
 */
@Service
public class RegistrySyncLeaseService {
    private static final Set<GithubSyncFailureReason> REGISTRY_FAILURE_REASONS = Set.of(
            GithubSyncFailureReason.UPSTREAM_UNAVAILABLE,
            GithubSyncFailureReason.PAYWALLED,
            GithubSyncFailureReason.NOT_DOWNLOADABLE);
    /** Fallback when a caller ends or fails a batch without a retry schedule: never null on RETRY_WAIT. */
    private static final Duration DEFAULT_RETRY_BACKOFF = Duration.ofSeconds(60);

    private final RegistrySyncTaskRepository tasks;
    private final RegistrySkillCheckService skillCheck;
    private final RegistrySourceRepository sources;
    private final Duration leaseDuration;
    private final SecureRandom random = new SecureRandom();

    public RegistrySyncLeaseService(RegistrySyncTaskRepository tasks,
                                    RegistrySkillCheckService skillCheck,
                                    RegistrySourceRepository sources,
                                    @Value("${skillhub.github-sync.lease-duration:PT5M}") Duration leaseDuration) {
        if (leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("GitHub sync lease duration must be positive");
        }
        this.tasks = tasks;
        this.skillCheck = skillCheck;
        this.sources = sources;
        this.leaseDuration = leaseDuration;
    }

    @Transactional
    public Optional<Leased> claim(String workerId, List<String> capabilities) {
        if (capabilities == null || capabilities.size() > 32 || capabilities.stream().anyMatch(
                value -> value == null || value.isBlank() || value.length() > 128
                        || value.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("Invalid registry worker capabilities");
        }
        if (workerId == null || workerId.isBlank() || workerId.length() > 128
                || workerId.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("workerId must contain 1 to 128 printable characters");
        }
        byte[] tokenBytes = new byte[32];
        random.nextBytes(tokenBytes);
        String token = HexFormat.of().formatHex(tokenBytes);
        Instant now = Instant.now();
        return tasks.claim(GithubSyncTaskKind.REGISTRY_SYNC, workerId, hash(token), now,
                        now.plus(leaseDuration), capabilities.toArray(String[]::new))
                .map(task -> new Leased(task, token));
    }

    /** @return whether the task id belongs to the registry batch table (routes shared endpoints) */
    public boolean owns(UUID taskId) {
        return taskId != null && tasks.findSourceIdByTask(taskId).isPresent();
    }

    @Transactional
    public GithubPackageAdmissionResult admitPackage(UUID taskId, long generation, String token,
            String commitSha, String skillPath) {
        if (!validLease(taskId, generation, token)) {
            return GithubPackageAdmissionResult.rejected(GithubPackageAdmissionResult.Status.LEASE_STALE);
        }
        // Same coordinate contract as the GitHub path: content-addressed commit, slug path.
        if (commitSha == null || !commitSha.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("commitSha must be a lowercase content SHA-256 prefix");
        }
        if (skillPath == null || skillPath.isBlank() || skillPath.length() > 1024) {
            throw new IllegalArgumentException("skillPath is required");
        }
        return tasks.admitPackage(taskId, generation, hash(token), commitSha, skillPath, Instant.now());
    }

    @Transactional
    public Optional<Instant> renew(UUID taskId, long generation, String token) {
        if (!validLease(taskId, generation, token)) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        return tasks.renew(taskId, generation, hash(token), now, now.plus(leaseDuration));
    }

    @Transactional
    public boolean updateCursor(UUID taskId, long generation, String token, int cursorPage) {
        if (!validLease(taskId, generation, token)) {
            return false;
        }
        if (cursorPage < 1) {
            throw new IllegalArgumentException("cursorPage must be a positive page number");
        }
        return tasks.updateCursor(taskId, generation, hash(token), cursorPage, Instant.now());
    }

    @Transactional
    public boolean complete(UUID taskId, long generation, String token, int lastPage,
                            boolean complete, Instant retryAt, Integer upstreamTotal) {
        if (!validLease(taskId, generation, token)) {
            return false;
        }
        if (lastPage < 1) {
            throw new IllegalArgumentException("pathCheckpoint must be a positive page number");
        }
        if (upstreamTotal != null && upstreamTotal < 0) {
            throw new IllegalArgumentException("upstreamTotal must not be negative");
        }
        Instant now = Instant.now();
        if (complete && retryAt != null) {
            throw new IllegalArgumentException("a completed registry batch has no retry schedule");
        }
        if (retryAt == null) {
            retryAt = now.plus(DEFAULT_RETRY_BACKOFF);
        }
        if (!retryAt.isAfter(now)) {
            throw new IllegalArgumentException("retryAt must be in the future");
        }
        boolean accepted = tasks.complete(taskId, generation, hash(token), lastPage, complete, retryAt, now);
        if (accepted && upstreamTotal != null) {
            // The worker is the only caller that sees the upstream total; persist its snapshot
            // (0 allowed: forces the probe again) for the next scheduler round.
            tasks.findSourceIdByTask(taskId).ifPresent(sourceId -> sources.recordLastTotal(sourceId, upstreamTotal));
        }
        return accepted;
    }

    @Transactional
    public Optional<Instant> fail(UUID taskId, long generation, String token,
                                  GithubSyncFailureReason reason, Instant retryAt) {
        if (!validLease(taskId, generation, token)) {
            return Optional.empty();
        }
        if (reason == null || !REGISTRY_FAILURE_REASONS.contains(reason)) {
            throw new IllegalArgumentException("failure reason must be a registry sync reason");
        }
        Instant now = Instant.now();
        if (retryAt == null) {
            retryAt = now.plus(DEFAULT_RETRY_BACKOFF);
        }
        if (!retryAt.isAfter(now)) {
            throw new IllegalArgumentException("retryAt must be in the future");
        }
        return tasks.fail(taskId, generation, hash(token), reason.name(), retryAt, now);
    }

    @Transactional
    public Optional<RegistrySkillCheckService.CheckResult> checkSkill(UUID taskId, long generation,
                                                                     String token, RegistrySkillPayload payload) {
        if (!validLease(taskId, generation, token)
                || !tasks.verifyLease(taskId, generation, hash(token), Instant.now())) {
            return Optional.empty();
        }
        return Optional.of(skillCheck.check(taskId, payload));
    }

    private boolean validLease(UUID taskId, long generation, String token) {
        return taskId != null && generation >= 1 && token != null && token.length() == 64
                && token.chars().allMatch(value -> (value >= '0' && value <= '9')
                || (value >= 'a' && value <= 'f'));
    }

    private String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public record Leased(RegistrySyncTask task, String token) {}
}
