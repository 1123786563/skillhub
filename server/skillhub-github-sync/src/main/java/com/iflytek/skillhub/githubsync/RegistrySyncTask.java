package com.iflytek.skillhub.githubsync;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Persisted registry scan-batch facts returned by an atomic claim; the raw lease token is never stored here. */
public record RegistrySyncTask(
        UUID taskId,
        long sourceId,
        String baseUrl,
        Integer pageFrom,
        Integer pageTo,
        int pageSize,
        Integer cursorPage,
        long leaseGeneration,
        Instant leaseExpiresAt,
        List<String> requiredCapabilities,
        Long platformControlVersion) {

    public RegistrySyncTask {
        requiredCapabilities = List.copyOf(requiredCapabilities);
    }
}
