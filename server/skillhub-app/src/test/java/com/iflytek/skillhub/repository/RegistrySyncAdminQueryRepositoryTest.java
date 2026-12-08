package com.iflytek.skillhub.repository;

import com.iflytek.skillhub.support.PostgresTestImage;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Testcontainers
class RegistrySyncAdminQueryRepositoryTest {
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

    private long enabledSource() {
        // V150 seeds the skillhub.cn row PAUSED; tests enable that same row.
        return jdbc.queryForObject("""
                INSERT INTO registry_source (base_url, status)
                VALUES ('https://api.skillhub.cn', 'ENABLED')
                ON CONFLICT (base_url) DO UPDATE SET status = 'ENABLED' RETURNING id
                """, Long.class);
    }

    private void batch(long sourceId, int pageTo, String status) {
        jdbc.update("""
                INSERT INTO registry_sync_task (id, source_id, page_from, page_to, page_size, status)
                VALUES (?, ?, 1, ?, 100, ?)
                """, UUID.randomUUID(), sourceId, pageTo, status);
    }

    @Test
    void scanProgressDescribesOnlyTheLatestRound() {
        long sourceId = enabledSource();

        // Round 1: fully finished, two batches, inserted an hour ago (production inserts
        // each batch in its own transaction, so rounds have distinct creation times).
        batch(sourceId, 50, "ACQUISITION_COMPLETE");
        batch(sourceId, 100, "ACQUISITION_COMPLETE");
        jdbc.update("""
                UPDATE registry_sync_task SET created_at = CURRENT_TIMESTAMP - INTERVAL '1 hour'
                WHERE source_id = ?
                """, sourceId);
        // Round 2: one completed batch, one still open.
        batch(sourceId, 150, "ACQUISITION_COMPLETE");
        batch(sourceId, 200, "RETRY_WAIT");

        var progress = new RegistrySyncAdminQueryRepository(jdbc).scanProgress();
        assertThat(progress).hasSize(1);
        var scan = progress.get(0);
        assertThat(scan.sourceId()).isEqualTo(sourceId);
        assertThat(scan.baseUrl()).isEqualTo("https://api.skillhub.cn");
        assertThat(scan.status()).isEqualTo("ENABLED");
        assertThat(scan.totalPages()).isEqualTo(200);
        assertThat(scan.completed()).isEqualTo(1);
        assertThat(scan.inProgress()).isEqualTo(1);
    }

    @Test
    void sourceWithoutRoundsReportsZeroProgress() {
        enabledSource();

        var scan = new RegistrySyncAdminQueryRepository(jdbc).scanProgress().get(0);
        assertThat(scan.totalPages()).isZero();
        assertThat(scan.completed()).isZero();
        assertThat(scan.inProgress()).isZero();
    }
}
