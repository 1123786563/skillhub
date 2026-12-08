package com.iflytek.skillhub.githubsync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Pre-admission diff gate for one catalog entry observed by a REGISTRY_SYNC scan. {@code skip=true}
 * requires both an unchanged baseline digest and a delivered ingestion for the same version
 * (ruling R8: a baseline recorded before a failed download must not block the retry), and only
 * refreshes last_seen_at. {@code skip=false} admits the worker to collect the package — with
 * {@code changed=true} when the baseline was inserted or updated, {@code changed=false} when only
 * the missing delivery is being retried.
 */
@Service
public class RegistrySkillCheckService {
    private static final ObjectMapper RAW_JSON = new ObjectMapper();

    private final RegistrySyncTaskRepository tasks;
    private final RegistrySkillRepository skills;

    public RegistrySkillCheckService(RegistrySyncTaskRepository tasks, RegistrySkillRepository skills) {
        this.tasks = tasks;
        this.skills = skills;
    }

    @Transactional
    public CheckResult check(UUID taskId, RegistrySkillPayload payload) {
        if (taskId == null) {
            throw new IllegalArgumentException("taskId is required");
        }
        if (payload == null || payload.namespace() == null || payload.namespace().isBlank()
                || payload.slug() == null || payload.slug().isBlank()) {
            throw new IllegalArgumentException("registry skill namespace and slug are required");
        }
        long sourceId = tasks.findSourceIdByTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("unknown registry sync task " + taskId));
        RegistrySkillRecord observed = new RegistrySkillRecord(sourceId, payload.namespace(), payload.slug(),
                payload.name(), payload.description(), payload.descriptionZh(), payload.version(),
                payload.category(), payload.tags(), rawJson(payload));
        if (skills.upsert(observed)) {
            return new CheckResult(false, true);
        }
        // R8: an unchanged digest is not delivery evidence — a previous round may have recorded
        // this baseline and then failed to collect the package. Skip only when this exact version
        // already reached ingestion; a null version has no reliable ingestion signal
        // (ingestion registry_version may be null), so it re-admits every round.
        if (payload.version() == null || !skills.existsIngestion(
                sourceId, payload.namespace(), payload.slug(), payload.version())) {
            return new CheckResult(false, false);
        }
        skills.findByIdentity(sourceId, payload.namespace(), payload.slug())
                .ifPresent(baseline -> skills.touch(baseline.id(), Instant.now()));
        return new CheckResult(true, false);
    }

    /**
     * The verbatim upstream record is the true provenance; the mapped payload is only the fallback
     * snapshot when the worker did not send one. Upstream churn fields never arrive either way.
     */
    private String rawJson(RegistrySkillPayload payload) {
        if (payload.raw() != null) {
            try {
                RAW_JSON.readTree(payload.raw());
            } catch (JsonProcessingException exception) {
                throw new IllegalArgumentException("registry skill raw must be a JSON object", exception);
            }
            return payload.raw();
        }
        try {
            return RAW_JSON.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize registry skill payload", exception);
        }
    }

    public record CheckResult(boolean skip, boolean changed) {}
}
