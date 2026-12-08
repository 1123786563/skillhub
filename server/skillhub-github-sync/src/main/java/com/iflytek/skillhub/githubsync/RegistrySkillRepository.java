package com.iflytek.skillhub.githubsync;

import java.time.Instant;
import java.util.Optional;

public interface RegistrySkillRepository {
    /** @return whether the row was inserted or its stable digest differed from the baseline */
    boolean upsert(RegistrySkillRecord skill);

    void touch(long id, Instant now);

    Optional<RegistrySkill> findByIdentity(long sourceId, String upstreamNamespace, String slug);

    /** @return the most recently seen baseline row for a slug, resolving its upstream namespace */
    Optional<RegistrySkill> findNewestBySourceAndSlug(long sourceId, String slug);

    /** @return whether a package for this exact coordinate and version already reached ingestion */
    boolean existsIngestion(long sourceId, String upstreamNamespace, String slug, String version);
}
