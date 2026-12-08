package com.iflytek.skillhub.githubsync;

import java.time.Instant;

/** Persisted baseline row of one upstream skill, keyed by source + upstream namespace + slug. */
public record RegistrySkill(
        long id,
        long sourceId,
        String upstreamNamespace,
        String slug,
        String stableDigest,
        Instant firstSeenAt,
        Instant lastSeenAt) {}
