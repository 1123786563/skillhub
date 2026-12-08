package com.iflytek.skillhub.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.support.PostgresTestImage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REGISTRY_SYNC wire contract: registry claim payload, capability gating, the skill-check
 * diff gate, cursor resume and package-report registry provenance.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
@TestPropertySource(properties = {
        "skillhub.builtin-skills.enabled=false",
        "skillhub.github-sync.service-tokens=fixture-registry-service-token-32-characters"
})
class GithubSyncInternalControllerRegistryTest {
    private static final String CLAIM = "/internal/github-sync/v1/tasks/claim";
    private static final String TOKEN = "fixture-registry-service-token-32-characters";
    private static final String[] CAPABILITIES = {"registry-sync/v1", "platform-pause/v1"};

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresTestImage.name());

    @TempDir
    static java.nio.file.Path storageDir;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("skillhub.storage.local.base-path", () -> storageDir.toAbsolutePath().toString());
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private JdbcTemplate jdbc;

    private long enabledSource() {
        return jdbc.queryForObject("""
                INSERT INTO registry_source (base_url, status) VALUES ('https://api.skillhub.cn', 'ENABLED')
                ON CONFLICT (base_url) DO UPDATE SET status = 'ENABLED' RETURNING id
                """, Long.class);
    }

    private UUID pendingTask(long sourceId) {
        UUID taskId = UUID.randomUUID();
        jdbc.update("INSERT INTO registry_sync_task (id, source_id, page_from, page_to, page_size, status) "
                + "VALUES (?, ?, 1, 10, 100, 'PENDING')", taskId, sourceId);
        return taskId;
    }

    private JsonNode claimRegistry() throws Exception {
        MvcResult result = mockMvc.perform(post(CLAIM)
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(java.util.Map.of(
                                "workerId", "registry-worker", "protocolMajor", 1,
                                "kind", "REGISTRY_SYNC", "capabilities", java.util.List.of(CAPABILITIES)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("REGISTRY_SYNC"))
                .andReturn();
        return mapper.readTree(result.getResponse().getContentAsString());
    }

    @Test
    void registryClaimIsGatedOnCapabilityAndReturnsRegistryBlock() throws Exception {
        long sourceId = enabledSource();
        UUID taskId = pendingTask(sourceId);

        // Without registry-sync/v1 the worker must not receive the registry task.
        mockMvc.perform(post(CLAIM)
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(java.util.Map.of(
                                "workerId", "old-worker", "protocolMajor", 1,
                                "kind", "REGISTRY_SYNC", "capabilities", java.util.List.of("platform-pause/v1")))))
                .andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT status FROM registry_sync_task WHERE id = ?", String.class, taskId))
                .isEqualTo("PENDING");

        JsonNode claimed = claimRegistry();
        assertThat(claimed.get("taskId").asText()).isEqualTo(taskId.toString());
        assertThat(claimed.get("sourceId").asLong()).isEqualTo(sourceId);
        assertThat(claimed.get("lease").get("generation").asLong()).isEqualTo(1);
        assertThat(claimed.get("token")).isNull();
        assertThat(claimed.get("credential")).isNull();
        assertThat(claimed.get("discovery")).isNull();
        assertThat(claimed.get("repository")).isNull();
        assertThat(claimed.get("registry").get("baseUrl").asText()).isEqualTo("https://api.skillhub.cn");
        assertThat(claimed.get("registry").get("pageFrom").asInt()).isEqualTo(1);
        assertThat(claimed.get("registry").get("pageTo").asInt()).isEqualTo(10);
        assertThat(claimed.get("registry").get("pageSize").asInt()).isEqualTo(100);
        assertThat(claimed.get("registry").get("cursorPage")).isNull();
    }

    @Test
    void skillCheckAdmitsNewSkillWithRawProvenanceAndRetriesUndelivered() throws Exception {
        long sourceId = enabledSource();
        pendingTask(sourceId);
        JsonNode claimed = claimRegistry();
        UUID taskId = UUID.fromString(claimed.get("taskId").asText());
        String lease = "\"lease\":" + mapper.writeValueAsString(claimed.get("lease"));
        String registrySkill = registrySkillJson("{\"slug\":\"demo\",\"downloads\":42}");

        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/registry-skill-check")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{" + lease + ",\"registrySkill\":" + registrySkill + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registrySkip").value(false))
                .andExpect(jsonPath("$.baselineChanged").value(true));

        String rawJson = jdbc.queryForObject(
                "SELECT raw_json::text FROM registry_skill WHERE slug = 'demo'", String.class);
        assertThat(rawJson).contains("\"downloads\"").contains("42").contains("\"slug\"").contains("demo");
        assertThat(jdbc.queryForObject(
                "SELECT upstream_namespace FROM registry_skill WHERE slug = 'demo'", String.class))
                .isEqualTo("apify");

        // Identical stable content but no delivered ingestion yet (ruling R8): the second check
        // re-admits for a delivery retry instead of skipping, without rewriting the baseline.
        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/registry-skill-check")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{" + lease + ",\"registrySkill\":" + registrySkill + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registrySkip").value(false))
                .andExpect(jsonPath("$.baselineChanged").value(false));

        // A stale lease proof is rejected instead of mutating the baseline.
        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/registry-skill-check")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":{\"generation\":99,\"token\":\"" + "a".repeat(64)
                                + "\"},\"registrySkill\":" + registrySkill + "}"))
                .andExpect(status().isConflict());
    }

    @Test
    void cursorPersistsAndReclaimResumesFromNewCursorPage() throws Exception {
        long sourceId = enabledSource();
        pendingTask(sourceId);
        JsonNode claimed = claimRegistry();
        UUID taskId = UUID.fromString(claimed.get("taskId").asText());
        String lease = mapper.writeValueAsString(claimed.get("lease"));

        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/registry-cursor")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"cursorPage\":3}"))
                .andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT cursor_page FROM registry_sync_task WHERE id = ?",
                Integer.class, taskId)).isEqualTo(3);

        // Releasing the batch with INCOMPLETE keeps a non-null retry_at (no immediate hot re-claim).
        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/complete")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"coverage\":\"INCOMPLETE\",\"pathCheckpoint\":\"3\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RETRY_WAIT"));
        assertThat(jdbc.queryForObject("SELECT retry_at FROM registry_sync_task WHERE id = ?",
                Timestamp.class, taskId)).isNotNull();

        jdbc.update("UPDATE registry_sync_task SET retry_at = CURRENT_TIMESTAMP - interval '1 second' WHERE id = ?", taskId);
        JsonNode resumed = claimRegistry();
        assertThat(resumed.get("taskId").asText()).isEqualTo(taskId.toString());
        assertThat(resumed.get("registry").get("cursorPage").asInt()).isEqualTo(3);
    }

    @Test
    void completeWithUpstreamTotalPersistsSourceSnapshot() throws Exception {
        long sourceId = enabledSource();
        pendingTask(sourceId);
        JsonNode claimed = claimRegistry();
        UUID taskId = UUID.fromString(claimed.get("taskId").asText());
        String lease = mapper.writeValueAsString(claimed.get("lease"));

        // Absent upstreamTotal leaves the persisted snapshot untouched.
        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/complete")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"coverage\":\"INCOMPLETE\",\"pathCheckpoint\":\"5\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT last_total FROM registry_source WHERE id = ?",
                Integer.class, sourceId)).isZero();

        jdbc.update("UPDATE registry_sync_task SET retry_at = CURRENT_TIMESTAMP - interval '1 second' WHERE id = ?", taskId);
        JsonNode resumed = claimRegistry();

        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/complete")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + mapper.writeValueAsString(resumed.get("lease"))
                                + ",\"coverage\":\"COMPLETE\",\"pathCheckpoint\":\"10\",\"upstreamTotal\":257566}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACQUISITION_COMPLETE"));
        assertThat(jdbc.queryForObject("SELECT last_total FROM registry_source WHERE id = ?",
                Integer.class, sourceId)).isEqualTo(257566);
    }

    @Test
    void failWithoutRetryAtStillWritesNonNullRetryAt() throws Exception {
        long sourceId = enabledSource();
        pendingTask(sourceId);
        JsonNode claimed = claimRegistry();
        UUID taskId = UUID.fromString(claimed.get("taskId").asText());

        MvcResult failed = mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/fail")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + mapper.writeValueAsString(claimed.get("lease"))
                                + ",\"reason\":\"UPSTREAM_UNAVAILABLE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RETRY_WAIT"))
                .andReturn();
        assertThat(mapper.readTree(failed.getResponse().getContentAsString()).get("retryAt")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT retry_at FROM registry_sync_task WHERE id = ?",
                Timestamp.class, taskId)).isNotNull();
        assertThat(jdbc.queryForObject("SELECT failure_reason FROM registry_sync_task WHERE id = ?",
                String.class, taskId)).isEqualTo("UPSTREAM_UNAVAILABLE");
    }

    @Test
    void packageReportPersistsRegistryProvenanceColumns() throws Exception {
        long sourceId = enabledSource();
        pendingTask(sourceId);
        JsonNode claimed = claimRegistry();
        UUID taskId = UUID.fromString(claimed.get("taskId").asText());
        String lease = mapper.writeValueAsString(claimed.get("lease"));
        long namespaceId = jdbc.queryForObject(
                "SELECT id FROM namespace WHERE slug = 'skillhub-cn'", Long.class);

        // Baseline the skill first so the report can resolve the upstream namespace.
        String registrySkill = registrySkillJson("{\"slug\":\"demo\"}");
        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/registry-skill-check")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"registrySkill\":" + registrySkill + "}"))
                .andExpect(status().isOk());

        // Real delivery chain through the REGISTRY_SYNC task id: admission (sentinel
        // repository_id = registry source), upload authorization, streamed content, report.
        byte[] content = new byte[12];
        new java.security.SecureRandom().nextBytes(content);
        String commitSha = sha256Hex(content).substring(0, 40);
        String packageSha = sha256Hex(content);
        MvcResult admitted = mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/package-admissions")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"commitSha\":\"" + commitSha
                                + "\",\"skillPath\":\"demo\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.admissionId").exists())
                .andReturn();
        UUID admissionId = UUID.fromString(mapper.readTree(
                admitted.getResponse().getContentAsString()).get("admissionId").asText());
        var admissionRow = jdbc.queryForMap(
                "SELECT namespace_id, repository_id FROM github_sync_package_admission WHERE id = ?", admissionId);
        assertThat(admissionRow.get("namespace_id")).isEqualTo(namespaceId);
        assertThat(admissionRow.get("repository_id")).isEqualTo(sourceId);

        MvcResult authorized = mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/upload-authorizations")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"admissionId\":\"" + admissionId
                                + "\",\"commitSha\":\"" + commitSha + "\",\"skillPath\":\"demo\","
                                + "\"sizeBytes\":12,\"sha256\":\"" + packageSha + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode authorization = mapper.readTree(authorized.getResponse().getContentAsString());
        UUID uploadId = UUID.fromString(authorization.get("uploadId").asText());
        mockMvc.perform(put(authorization.get("uploadUrl").asText())
                        .header("Authorization", "Bearer " + TOKEN)
                        .header("X-Upload-Ticket", authorization.get("uploadTicket").asText())
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(content))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/packages/report")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"admissionId\":\"" + admissionId
                                + "\",\"commitSha\":\"" + commitSha
                                + "\",\"skillPath\":\"demo\",\"uploadId\":\"" + uploadId
                                + "\",\"sizeBytes\":12,\"sha256\":\"" + packageSha
                                + "\",\"sourceVersion\":\"1.4.2\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("RECEIVED"));

        var ingestion = jdbc.queryForMap(
                "SELECT registry_namespace, registry_slug, registry_version, upstream_download_url "
                        + "FROM github_sync_package_ingestion WHERE task_id = ?", taskId);
        assertThat(ingestion.get("registry_namespace")).isEqualTo("apify");
        assertThat(ingestion.get("registry_slug")).isEqualTo("demo");
        assertThat(ingestion.get("registry_version")).isEqualTo("1.4.2");
        assertThat(ingestion.get("upstream_download_url"))
                .isEqualTo("https://api.skillhub.cn/api/v1/download?slug=demo&namespace=apify");

        // R8: with the package delivered and reported, an unchanged catalog entry now skips.
        mockMvc.perform(post("/internal/github-sync/v1/tasks/" + taskId + "/registry-skill-check")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lease\":" + lease + ",\"registrySkill\":"
                                + registrySkillJson("{\"slug\":\"demo\"}") + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registrySkip").value(true))
                .andExpect(jsonPath("$.baselineChanged").value(false));
    }

    /** Serializes the wire registrySkill with raw as a JSON string carrying the verbatim record. */
    private String registrySkillJson(String raw) throws Exception {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("namespace", "apify");
        payload.put("slug", "demo");
        payload.put("name", "Demo");
        payload.put("description", "Demo skill");
        payload.put("descriptionZh", "演示技能");
        payload.put("version", "1.4.2");
        payload.put("category", "tooling");
        payload.put("tags", java.util.List.of("pdf", "docs"));
        payload.put("raw", raw);
        return mapper.writeValueAsString(payload);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
