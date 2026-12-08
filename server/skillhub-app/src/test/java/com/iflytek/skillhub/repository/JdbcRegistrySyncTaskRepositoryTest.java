package com.iflytek.skillhub.repository;

import com.iflytek.skillhub.support.PostgresTestImage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.githubsync.GithubSyncTaskKind;
import com.iflytek.skillhub.githubsync.RegistrySkillRecord;
import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.infra.jpa.JdbcRegistrySkillRepository;
import com.iflytek.skillhub.infra.jpa.JdbcRegistrySourceRepository;
import com.iflytek.skillhub.infra.jpa.JdbcRegistrySyncTaskRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Testcontainers
class JdbcRegistrySyncTaskRepositoryTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresTestImage.name());

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired
    private JdbcTemplate jdbc;

    private static final String[] REGISTRY_AND_PLATFORM =
            {"registry-sync/v1", "platform-pause/v1"};

    private long enabledSource() {
        // V150 seeds the skillhub.cn row PAUSED; tests enable that same row instead of
        // colliding with its unique base_url.
        return jdbc.queryForObject("""
                INSERT INTO registry_source (base_url, status)
                VALUES ('https://api.skillhub.cn', 'ENABLED')
                ON CONFLICT (base_url) DO UPDATE SET status = 'ENABLED' RETURNING id
                """, Long.class);
    }

    private UUID pendingTask(long sourceId, int pageFrom, int pageTo) {
        UUID taskId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO registry_sync_task (id, source_id, page_from, page_to, page_size, status)
                VALUES (?, ?, ?, ?, 100, 'PENDING')
                """, taskId, sourceId, pageFrom, pageTo);
        return taskId;
    }

    private void setPlatformPaused(boolean paused) {
        jdbc.update("""
                UPDATE github_platform_collection_control SET paused = ?
                WHERE namespace_id = (SELECT id FROM namespace WHERE slug = 'skillhub-cn')
                """, paused);
    }

    @Test
    void claimWithoutRegistryCapabilityLeavesTaskUnclaimed() {
        long sourceId = enabledSource();
        UUID taskId = pendingTask(sourceId, 1, 50);
        var repository = new JdbcRegistrySyncTaskRepository(jdbc);
        Instant now = Instant.now();

        assertThat(repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), new String[0])).isEmpty();
        // The skillhub-cn catalog always has a platform control row, so platform-pause/v1 is
        // required as well: registry-sync/v1 alone must not be enough.
        assertThat(repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), new String[] {"registry-sync/v1"})).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isEqualTo("PENDING");
        assertThat(repository.countInProgress(sourceId)).isEqualTo(1);
    }

    @Test
    void claimWithRegistryAndPlatformCapabilitiesLeasesPendingTask() {
        long sourceId = enabledSource();
        UUID taskId = pendingTask(sourceId, 1, 50);
        var repository = new JdbcRegistrySyncTaskRepository(jdbc);
        Instant now = Instant.now();

        var claimed = repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM);
        assertThat(claimed).isPresent();
        var lease = claimed.orElseThrow();
        assertThat(lease.taskId()).isEqualTo(taskId);
        assertThat(lease.sourceId()).isEqualTo(sourceId);
        assertThat(lease.baseUrl()).isEqualTo("https://api.skillhub.cn");
        assertThat(lease.pageFrom()).isEqualTo(1);
        assertThat(lease.pageTo()).isEqualTo(50);
        assertThat(lease.pageSize()).isEqualTo(100);
        assertThat(lease.cursorPage()).isNull();
        assertThat(lease.leaseGeneration()).isEqualTo(1);
        assertThat(lease.leaseExpiresAt()).isAfter(now);
        assertThat(lease.requiredCapabilities())
                .containsExactly("registry-sync/v1", "platform-pause/v1");
        assertThat(lease.platformControlVersion()).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT status FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isEqualTo("LEASED");
        assertThat(jdbc.queryForObject("SELECT worker_id FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isEqualTo("worker-a");

        // A second worker cannot claim the same live lease...
        assertThat(repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-b", "b".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM)).isEmpty();
        // ...but an expired lease is reclaimed with a new generation.
        jdbc.update("UPDATE registry_sync_task SET lease_expires_at = ? WHERE id = ?",
                Timestamp.from(now.minusSeconds(1)), taskId);
        var reclaimed = repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-b", "b".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM);
        assertThat(reclaimed).isPresent();
        assertThat(reclaimed.orElseThrow().leaseGeneration()).isEqualTo(2);
        assertThat(reclaimed.orElseThrow().leaseExpiresAt()).isAfter(now);
    }

    @Test
    void platformPauseBlocksRegistryClaims() {
        long sourceId = enabledSource();
        pendingTask(sourceId, 1, 50);
        var repository = new JdbcRegistrySyncTaskRepository(jdbc);
        Instant now = Instant.now();
        setPlatformPaused(true);

        assertThat(repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM)).isEmpty();

        setPlatformPaused(false);
        assertThat(repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM)).isPresent();
    }

    @Test
    void pausedSourceBlocksClaimsAndFindEnabledSkipsIt() {
        long sourceId = enabledSource();
        pendingTask(sourceId, 1, 50);
        var tasks = new JdbcRegistrySyncTaskRepository(jdbc);
        var sources = new JdbcRegistrySourceRepository(jdbc);
        Instant now = Instant.now();

        assertThat(sources.findEnabled()).extracting(RegistrySource::id).contains(sourceId);
        assertThat(sources.updateStatus(sourceId, "PAUSED")).isTrue();
        assertThat(sources.findEnabled()).extracting(RegistrySource::id).doesNotContain(sourceId);
        assertThat(tasks.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM)).isEmpty();
    }

    @Test
    void leaseLifecycleRenewsCursorAndCompletes() {
        long sourceId = enabledSource();
        UUID taskId = pendingTask(sourceId, 1, 50);
        var repository = new JdbcRegistrySyncTaskRepository(jdbc);
        Instant now = Instant.now();
        var lease = repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM).orElseThrow();

        Instant renewedAt = now.plusSeconds(60);
        assertThat(repository.renew(taskId, lease.leaseGeneration(), "a".repeat(64), renewedAt,
                renewedAt.plusSeconds(300))).hasValueSatisfying(expires -> assertThat(expires).isAfter(renewedAt));
        assertThat(repository.renew(taskId, lease.leaseGeneration() + 1, "a".repeat(64), renewedAt,
                renewedAt.plusSeconds(300))).isEmpty();
        assertThat(repository.renew(taskId, lease.leaseGeneration(), "f".repeat(64), renewedAt,
                renewedAt.plusSeconds(300))).isEmpty();
        assertThat(repository.verifyLease(taskId, lease.leaseGeneration(), "a".repeat(64), renewedAt)).isTrue();
        assertThat(repository.verifyLease(taskId, lease.leaseGeneration(), "f".repeat(64), renewedAt)).isFalse();

        assertThat(repository.updateCursor(taskId, lease.leaseGeneration(), "a".repeat(64), 12, renewedAt)).isTrue();
        assertThat(repository.updateCursor(taskId, lease.leaseGeneration() + 1, "a".repeat(64), 13, renewedAt)).isFalse();
        assertThat(jdbc.queryForObject("SELECT cursor_page FROM registry_sync_task WHERE id = ?",
                Integer.class, taskId)).isEqualTo(12);

        assertThat(repository.complete(taskId, lease.leaseGeneration(), "a".repeat(64), 50, true,
                renewedAt.plusSeconds(600), renewedAt)).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isEqualTo("ACQUISITION_COMPLETE");
        assertThat(jdbc.queryForObject("SELECT cursor_page FROM registry_sync_task WHERE id = ?",
                Integer.class, taskId)).isEqualTo(50);
        assertThat(jdbc.queryForObject("SELECT worker_id FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isNull();
        assertThat(jdbc.queryForObject("SELECT lease_token_hash FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isNull();
        assertThat(repository.countInProgress(sourceId)).isZero();
        assertThat(repository.complete(taskId, lease.leaseGeneration(), "a".repeat(64), 50, true,
                renewedAt.plusSeconds(600), renewedAt)).isFalse();
    }

    @Test
    void failMovesTaskToRetryWaitGatedByRetryAt() {
        long sourceId = enabledSource();
        UUID taskId = pendingTask(sourceId, 1, 50);
        var repository = new JdbcRegistrySyncTaskRepository(jdbc);
        Instant now = Instant.now();
        var lease = repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-a", "a".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM).orElseThrow();

        Instant retryAt = now.plusSeconds(600);
        assertThat(repository.fail(taskId, lease.leaseGeneration(), "a".repeat(64),
                "UPSTREAM_UNAVAILABLE", retryAt, now)).hasValue(retryAt);
        assertThat(jdbc.queryForObject("SELECT status FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isEqualTo("RETRY_WAIT");
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(repository.countInProgress(sourceId)).isEqualTo(1);

        assertThat(repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-b", "b".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM)).isEmpty();
        jdbc.update("UPDATE registry_sync_task SET retry_at = ? WHERE id = ?",
                Timestamp.from(now.minusSeconds(1)), taskId);
        assertThat(repository.claim(GithubSyncTaskKind.REGISTRY_SYNC, "worker-b", "b".repeat(64),
                now, now.plusSeconds(300), REGISTRY_AND_PLATFORM)).isPresent();
    }

    @Test
    void upsertReportsDigestChangesAgainstBaseline() {
        long sourceId = enabledSource();
        var repository = new JdbcRegistrySkillRepository(jdbc, new ObjectMapper());
        var first = new RegistrySkillRecord(sourceId, "skillhub", "demo-skill", "Demo Skill",
                "English description", "中文描述", "1.2.0", "tooling",
                List.of("b-tag", "a-tag"), "{\"slug\":\"demo-skill\"}");

        assertThat(first.stableDigest()).matches("[0-9a-f]{64}");
        assertThat(repository.upsert(first)).isTrue();

        var baseline = repository.findByIdentity(sourceId, "skillhub", "demo-skill");
        assertThat(baseline).isPresent();
        assertThat(baseline.orElseThrow().stableDigest()).isEqualTo(first.stableDigest());
        assertThat(baseline.orElseThrow().id()).isPositive();

        // Same stable content (tag order normalized away) is not a change.
        assertThat(repository.upsert(new RegistrySkillRecord(sourceId, "skillhub", "demo-skill",
                "Demo Skill", "English description", "中文描述", "1.2.0", "tooling",
                List.of("a-tag", "b-tag"), "{\"slug\":\"demo-skill\"}"))).isFalse();
        assertThat(repository.upsert(first)).isFalse();
        // Raw JSON churn alone is not a change either.
        assertThat(repository.upsert(new RegistrySkillRecord(sourceId, "skillhub", "demo-skill",
                "Demo Skill", "English description", "中文描述", "1.2.0", "tooling",
                List.of("a-tag", "b-tag"), "{\"slug\":\"demo-skill\",\"downloads\":42}"))).isFalse();
        // A new version is.
        assertThat(repository.upsert(new RegistrySkillRecord(sourceId, "skillhub", "demo-skill",
                "Demo Skill", "English description", "中文描述", "1.3.0", "tooling",
                List.of("a-tag", "b-tag"), "{\"slug\":\"demo-skill\"}"))).isTrue();

        assertThat(repository.findByIdentity(sourceId, "skillhub", "other-skill")).isEmpty();

        long skillId = baseline.orElseThrow().id();
        jdbc.update("UPDATE registry_skill SET last_seen_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(86400)), skillId);
        Instant touchedAt = Instant.now();
        repository.touch(skillId, touchedAt);
        assertThat(jdbc.queryForObject("SELECT last_seen_at FROM registry_skill WHERE id = ?",
                Timestamp.class, skillId).toInstant()).isAfter(touchedAt.minusSeconds(60));
    }

    @Test
    void findSourceIdByTaskMapsTaskRowToItsSource() {
        long sourceId = enabledSource();
        UUID taskId = pendingTask(sourceId, 1, 50);
        var repository = new JdbcRegistrySyncTaskRepository(jdbc);

        assertThat(repository.findSourceIdByTask(taskId)).contains(sourceId);
        assertThat(repository.findSourceIdByTask(UUID.randomUUID())).isEmpty();
    }

    @Test
    void insertBatchPersistsPendingRangeAndSnapshotReadsPreviousRound() {
        long sourceId = enabledSource();
        var repository = new JdbcRegistrySyncTaskRepository(jdbc);

        repository.insertBatch(sourceId, 251, 300, 100);

        assertThat(jdbc.queryForList("""
                        SELECT page_from || '-' || page_to || '-' || page_size || '-' || status
                        FROM registry_sync_task WHERE source_id = ?
                        """, String.class, sourceId))
                .containsExactly("251-300-100-PENDING");
        var snapshot = repository.lastRoundSnapshot(sourceId);
        assertThat(snapshot.startedAt()).isAfter(Instant.now().minusSeconds(60));

        var sourceRepository = new JdbcRegistrySourceRepository(jdbc);
        assertThat(sourceRepository.findById(sourceId).orElseThrow().lastTotal()).isZero();
        assertThat(sourceRepository.recordLastTotal(sourceId, 257566)).isTrue();
        assertThat(sourceRepository.findById(sourceId).orElseThrow().lastTotal()).isEqualTo(257566);

        long emptySource = jdbc.queryForObject("""
                INSERT INTO registry_source (base_url, status)
                VALUES ('https://registry-empty.example', 'ENABLED') RETURNING id
                """, Long.class);
        assertThat(repository.lastRoundSnapshot(emptySource).startedAt()).isNull();
    }
}
