package com.iflytek.skillhub.githubsync;

import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GithubSyncIngestionRepository {
    Optional<ClaimedIngestion> claim(UUID validationToken, Instant now, Instant expiresAt);

    boolean validated(UUID ingestionId, UUID validationToken, String contentSha256,
                      int warningCount, String evidenceJson, Instant now);

    boolean failed(UUID ingestionId, UUID validationToken, String reason,
                   Instant retryAt, String pathOutcome, Instant now);

    List<CleanupIngestion> claimCleanup(Instant now, Duration signedUrlGrace, int limit);

    void markCleaned(UUID ingestionId, Instant now);

    /**
     * 解除同步交付链对某技能的全部引用，使该技能可被正规硬删除流程移除：
     * 摄入行的 published_skill_id / published_version_id 置空（摄入行本身保留作交付审计），
     * 并移除该技能的来源路径绑定（技能删除后绑定即失效，下轮采集按新技能处理）。
     *
     * @return 被解除引用的摄入行数
     */
    int detachSkillReferences(long skillId);

    record ClaimedIngestion(UUID id, UUID validationToken, String objectKey, long sizeBytes,
                            String sha256, String skillPath, Long sourceId, int attempt) {}
    record CleanupIngestion(UUID id, String objectKey) {}
}
