package com.iflytek.skillhub.githubsync;

import java.time.Instant;

/** Upstream registry source configuration; sources start PAUSED and are enabled by an administrator. */
public record RegistrySource(
        long id,
        String baseUrl,
        String status,
        int scanIntervalMinutes,
        int batchPages,
        Instant createdAt,
        Instant updatedAt) {}
