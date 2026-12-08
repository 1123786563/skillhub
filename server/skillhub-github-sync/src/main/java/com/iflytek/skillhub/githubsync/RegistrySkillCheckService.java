package com.iflytek.skillhub.githubsync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Pre-admission diff gate for one catalog entry observed by a REGISTRY_SYNC scan. {@code skip=true}
 * means the baseline digest matched and only last_seen_at was refreshed; {@code skip=false} means
 * the baseline was inserted or updated by this check and the worker may collect the package.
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
        skills.findByIdentity(sourceId, payload.namespace(), payload.slug())
                .ifPresent(baseline -> skills.touch(baseline.id(), Instant.now()));
        return new CheckResult(true, false);
    }

    /** The wire payload is the closest raw snapshot Java ever sees; upstream churn fields never arrive. */
    private String rawJson(RegistrySkillPayload payload) {
        try {
            return RAW_JSON.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize registry skill payload", exception);
        }
    }

    public record CheckResult(boolean skip, boolean changed) {}
}
