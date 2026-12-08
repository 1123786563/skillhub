package com.iflytek.skillhub.service;

import com.iflytek.skillhub.githubsync.GithubSyncIngestionRepository;
import com.iflytek.skillhub.githubsync.GithubSyncPublicationRepository;
import com.iflytek.skillhub.support.PostgresTestImage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@Transactional
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {"skillhub.builtin-skills.enabled=false",
        "skillhub.security.scanner.enabled=true", "skillhub.security.scanner.mode=upload"})
class GithubSyncRegistryPublicationTest {
    @org.junit.jupiter.api.io.TempDir static java.nio.file.Path storageDirectory;
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresTestImage.name());
    @DynamicPropertySource static void postgres(DynamicPropertyRegistry registry) {
        registry.add("skillhub.storage.local.base-path", () -> storageDirectory.toString());
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }
    @org.springframework.boot.test.mock.mockito.MockBean
    org.springframework.data.redis.core.StringRedisTemplate redisTemplate;
    @org.springframework.boot.test.mock.mockito.MockBean
    org.redisson.api.RedissonClient redissonClient;
    @org.springframework.boot.test.mock.mockito.MockBean
    com.iflytek.skillhub.stream.ScanTaskConsumer scanTaskConsumer;

    @Autowired JdbcTemplate jdbc;
    @Autowired GithubSyncIngestionRepository ingestions;
    @Autowired GithubSyncPublicationRepository publications;
    @Autowired GithubSyncPublicationAppService publicationService;
    @Autowired GithubSyncArchiveValidator archiveValidator;
    @Autowired com.iflytek.skillhub.storage.ObjectStorageService storage;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    static final String TOKEN = "e".repeat(64), DIGEST = "b".repeat(64);
    // The cross-source concurrency test commits real rows, so every test method uses its own
    // upstream coordinate and Skill name to stay isolated from that committed state.
    final String runId = UUID.randomUUID().toString().substring(0, 8);
    final String REGISTRY_NAMESPACE = "skillhub";
    final String REGISTRY_SLUG = "registry-demo-" + runId;

    @Test
    void publishesRegistryIngestionIntoTheSkillhubCNNamespace() throws Exception {
        UUID ingestion = stageRegistryIngestion("first");
        var claim = claimSingle(ingestion);
        assertThat(claim.registryNamespace()).isEqualTo(REGISTRY_NAMESPACE);
        assertThat(claim.registrySlug()).isEqualTo(REGISTRY_SLUG);
        publicationService.process(claim);
        assertThat(status(ingestion)).isEqualTo("READY_FOR_REVIEW");
        long skillId = publishedSkill(ingestion);
        assertThat(jdbc.queryForObject("SELECT namespace_id FROM skill WHERE id=?", Long.class, skillId))
                .isEqualTo(skillhubCNNamespace());
        assertThat(jdbc.queryForObject(
                "SELECT github_sync_revision FROM skill_version WHERE github_sync_ingestion_id=?",
                Integer.class, ingestion)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM review_task WHERE github_sync_ingestion_id=?",
                Integer.class, ingestion)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM github_source_skill_binding WHERE namespace_id=?",
                Integer.class, skillhubCNNamespace())).isZero();
    }

    @Test
    void chainsChangedContentOntoThePreviouslyPublishedSkill() throws Exception {
        UUID first = stageRegistryIngestion("first");
        publicationService.process(claimSingle(first));
        long firstSkill = publishedSkill(first);
        UUID second = stageRegistryIngestion("changed");
        publicationService.process(claimSingle(second));
        assertThat(publishedSkill(second)).isEqualTo(firstSkill);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM skill_version WHERE skill_id=?",
                Integer.class, firstSkill)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT github_sync_revision FROM skill_version WHERE github_sync_ingestion_id=?",
                Integer.class, second)).isEqualTo(2);
        assertThat(status(first)).isEqualTo("SUPERSEDED");
    }

    @Test
    void settlesReingestedIdenticalContentAsNoChange() throws Exception {
        UUID first = stageRegistryIngestion("same");
        publicationService.process(claimSingle(first));
        long skillId = publishedSkill(first);
        UUID again = stageRegistryIngestion("same");
        publicationService.process(claimSingle(again));
        assertThat(status(again)).isEqualTo("NO_CHANGE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM skill_version WHERE skill_id=?",
                Integer.class, skillId)).isEqualTo(1);
    }

    @Test
    void keepsGithubCoordinateIngestionsOnTheSourceBoundPath() throws Exception {
        UUID ingestion = stageGithubIngestionWithoutSource();
        var claim = claimSingle(ingestion);
        assertThat(claim.registrySlug()).isNull();
        publicationService.process(claim);
        assertThat(status(ingestion)).isEqualTo("BLOCKED");
        assertThat(jdbc.queryForObject(
                "SELECT last_error_code FROM github_sync_package_ingestion WHERE id=?",
                String.class, ingestion)).isEqualTo("SOURCE_NOT_BOUND");
    }

    @Test
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void serializesCrossSourcePublicationOnTheRegistryCoordinate() throws Exception {
        UUID first = stageRegistryIngestion("first");
        var claimFirst = claimSingle(first);
        UUID second = stageRegistryIngestion("second", "https://mirror.api.skillhub.cn.example");
        assertThat(jdbc.queryForObject(
                "SELECT repository_id FROM github_sync_package_ingestion WHERE id=?",
                Long.class, second)).isNotEqualTo(
                jdbc.queryForObject("SELECT repository_id FROM github_sync_package_ingestion WHERE id=?",
                        Long.class, first));
        var claimSecond = claimSingle(second);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        var locked = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var holderPid = new java.util.concurrent.atomic.AtomicInteger();
        var workerPid = new java.util.concurrent.atomic.AtomicInteger();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            // One open transaction holds the registry-coordinate lock via a claim from source B.
            var holder = executor.submit(() -> transaction.executeWithoutResult(status -> {
                holderPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                assertThat(publications.lockAndVerify(claimSecond, Instant.now())).isTrue();
                locked.countDown();
                try {
                    assertThat(release.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException exception) {
                    throw new RuntimeException(exception);
                }
            }));
            assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var worker = executor.submit(() -> transaction.executeWithoutResult(status -> {
                workerPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                entered.countDown();
                try {
                    publicationService.process(claimFirst);
                } catch (java.io.IOException exception) {
                    throw new RuntimeException(exception);
                }
            }));
            assertThat(entered.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // A third connection observes actual PostgreSQL lock contention; thread timing is not proof.
            assertThat(blockedBy(holderPid.get(), workerPid.get()))
                    .as("publication from source A is blocked by source B's coordinate lock").isTrue();
            release.countDown();
            holder.get(30, java.util.concurrent.TimeUnit.SECONDS);
            worker.get(30, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(status(first)).isEqualTo("READY_FOR_REVIEW");
        // Once serialized, the second source's publication chains onto the first Skill.
        publicationService.process(claimSecond);
        assertThat(publishedSkill(second)).isEqualTo(publishedSkill(first));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM skill_version WHERE skill_id=?",
                Integer.class, publishedSkill(first))).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT github_sync_revision FROM skill_version WHERE github_sync_ingestion_id=?",
                Integer.class, second)).isEqualTo(2);
    }

    private boolean blockedBy(int blocker, int blocked) throws Exception {
        try (var observer = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = observer.prepareStatement("SELECT ? = ANY(pg_blocking_pids(?))")) {
            statement.setInt(1, blocker);
            statement.setInt(2, blocked);
            statement.setQueryTimeout(2);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                try (var result = statement.executeQuery()) {
                    result.next();
                    if (result.getBoolean(1)) {
                        return true;
                    }
                }
                Thread.sleep(10); // Poll pacing only; the database predicate determines success.
            }
            return false;
        }
    }

    private GithubSyncPublicationRepository.ClaimedPublication claimSingle(UUID ingestion) {
        var claim = publications.claim(UUID.randomUUID(), Instant.now(),
                Instant.now().plusSeconds(600)).orElseThrow();
        assertThat(claim.id()).isEqualTo(ingestion);
        return claim;
    }

    private String status(UUID ingestion) {
        return jdbc.queryForObject(
                "SELECT status FROM github_sync_package_ingestion WHERE id=?", String.class, ingestion);
    }

    private long publishedSkill(UUID ingestion) {
        return jdbc.queryForObject(
                "SELECT published_skill_id FROM github_sync_package_ingestion WHERE id=?",
                Long.class, ingestion);
    }

    private long skillhubCNNamespace() {
        return jdbc.queryForObject("SELECT id FROM namespace WHERE slug='skillhub-cn'", Long.class);
    }

    /** Stages one registry-coordinate package the way the REGISTRY_SYNC delivery chain leaves it. */
    private UUID stageRegistryIngestion(String content) throws Exception {
        return stageRegistryIngestion(content, "https://api.skillhub.cn.example");
    }

    private UUID stageRegistryIngestion(String content, String baseUrl) throws Exception {
        long source = jdbc.queryForObject(
                "INSERT INTO registry_source(base_url) VALUES (?) "
                        + "ON CONFLICT (base_url) DO UPDATE SET updated_at = now() RETURNING id",
                Long.class, baseUrl);
        long namespace = skillhubCNNamespace();
        UUID task = UUID.randomUUID(), admission = UUID.randomUUID(), upload = UUID.randomUUID(),
                ingestion = UUID.randomUUID(), validation = UUID.randomUUID();
        byte[] archive = archive(content);
        String archiveSha = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(archive));
        String key = "registry-publication/" + upload;
        storage.putObject(key, new java.io.ByteArrayInputStream(archive), archive.length,
                "application/zip");
        jdbc.update("""
                INSERT INTO registry_sync_task(id, source_id, page_from, page_to, page_size, status)
                VALUES (?,?,1,1,100,'ACQUISITION_COMPLETE')
                """, task, source);
        jdbc.update("""
                INSERT INTO github_sync_package_admission
                    (id, task_id, namespace_id, repository_id, commit_sha, skill_path, lease_generation)
                VALUES (?,?,?,?,?,?,'1')
                """, admission, task, namespace, source, archiveSha.substring(0, 40), REGISTRY_SLUG);
        jdbc.update("""
                INSERT INTO github_sync_staged_upload
                    (id, admission_id, object_key, mode, ticket_hash, size_bytes, sha256, status, expires_at)
                VALUES (?,?,?,'LOCAL_STREAM',?,1,?,'ACCEPTED',now()+INTERVAL '1 hour')
                """, upload, admission, key, DIGEST, DIGEST);
        jdbc.update("""
                INSERT INTO github_sync_package_ingestion
                    (id, task_id, admission_id, upload_id, namespace_id, repository_id,
                     commit_sha, skill_path, object_key, size_bytes, sha256, status,
                     validation_token, validation_expires_at,
                     registry_namespace, registry_slug, registry_version, upstream_download_url)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,'VALIDATING',?,?,?,?,?,?)
                """, ingestion, task, admission, upload, namespace, source,
                archiveSha.substring(0, 40), REGISTRY_SLUG, key, archive.length, archiveSha,
                validation, Timestamp.from(Instant.now().plusSeconds(3600)),
                REGISTRY_NAMESPACE, REGISTRY_SLUG, "1.2.3",
                "https://api.skillhub.cn.example/api/v1/download?namespace=skillhub&slug=registry-demo");
        var validated = archiveValidator.validate(key, archive.length, archiveSha, REGISTRY_SLUG);
        assertThat(ingestions.validated(ingestion, validation, validated.contentSha256(), 0,
                "{}", Instant.now())).isTrue();
        return ingestion;
    }

    /** Stages a GitHub-coordinate ingestion whose repository has no source binding. */
    private UUID stageGithubIngestionWithoutSource() {
        long namespace = jdbc.queryForObject(
                "SELECT id FROM namespace WHERE slug='github'", Long.class);
        UUID run = UUID.randomUUID(), task = UUID.randomUUID(), admission = UUID.randomUUID(),
                upload = UUID.randomUUID(), ingestion = UUID.randomUUID(), validation = UUID.randomUUID();
        String commit = task.toString().replace("-", "") + "00000000";
        jdbc.update("INSERT INTO github_sync_run(id,namespace_id,kind) VALUES (?,?,'REPOSITORY_SYNC')",
                run, namespace);
        jdbc.update("""
                INSERT INTO github_sync_task(id,run_id,namespace_id,kind,mode,status,dedupe_key,
                    snapshot_json,lease_generation)
                VALUES (?,?,?,'REPOSITORY_SYNC','FULL','ACQUISITION_COMPLETE',?,'{}'::jsonb,1)
                """, task, run, namespace, task.toString());
        jdbc.update("""
                INSERT INTO github_sync_package_admission
                    (id, task_id, namespace_id, repository_id, commit_sha, skill_path, lease_generation)
                VALUES (?,?,?,?,?,'skills/demo','1')
                """, admission, task, namespace, 987654L, commit);
        jdbc.update("""
                INSERT INTO github_sync_staged_upload
                    (id, admission_id, object_key, mode, ticket_hash, size_bytes, sha256, status, expires_at)
                VALUES (?,?,?,'LOCAL_STREAM',?,1,?,'ACCEPTED',now()+INTERVAL '1 hour')
                """, upload, admission, "registry-publication-github/" + upload, DIGEST, DIGEST);
        jdbc.update("""
                INSERT INTO github_sync_package_ingestion
                    (id, task_id, admission_id, upload_id, namespace_id, repository_id,
                     commit_sha, skill_path, object_key, size_bytes, sha256, status,
                     validation_token, validation_expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,'VALIDATING',?,?)
                """, ingestion, task, admission, upload, namespace, 987654L, commit,
                "skills/demo", "registry-publication-github/" + upload, 1, DIGEST,
                validation, Timestamp.from(Instant.now().plusSeconds(3600)));
        assertThat(ingestions.validated(ingestion, validation, DIGEST, 0, "{}", Instant.now())).isTrue();
        return ingestion;
    }

    private byte[] archive(String content) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("SKILL.md"));
            zip.write(("---\nname: Registry Demo " + runId + "\ndescription: Exercise the registry publication branch.\nlicense: MIT\n---\n# Registry demo\n\n" + content + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
}
