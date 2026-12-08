package com.iflytek.skillhub.db;

import com.iflytek.skillhub.githubsync.GithubSyncTaskKind;
import com.iflytek.skillhub.support.PostgresTestImage;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@Testcontainers
class RegistryUpstreamSourceMigrationTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(PostgresTestImage.name());

    @Test
    void newDeploymentCreatesOwnedSkillhubCnCatalogAndControlRow() {
        var fixture = beforeRegistryMigration("registry_upstream_clean");

        migrate(fixture.source(), fixture.schema(), "147");

        assertThat(fixture.jdbc().queryForObject("""
                SELECT type FROM namespace WHERE slug = 'skillhub-cn'
                """, String.class)).isEqualTo("CATALOG");
        assertThat(fixture.jdbc().queryForObject("""
                SELECT created_by FROM namespace WHERE slug = 'skillhub-cn'
                """, String.class)).isEqualTo("skillhub-cn-sync-publisher");
        assertThat(fixture.jdbc().queryForObject("""
                SELECT system_account FROM user_account WHERE id = 'skillhub-cn-sync-publisher'
                """, Boolean.class)).isTrue();
        assertThat(fixture.jdbc().queryForObject("""
                SELECT member.role FROM namespace_member member
                JOIN namespace ON namespace.id = member.namespace_id
                WHERE namespace.slug = 'skillhub-cn' AND member.user_id = 'skillhub-cn-sync-publisher'
                """, String.class)).isEqualTo("OWNER");
        assertThat(fixture.jdbc().queryForObject("""
                SELECT count(*) FROM github_platform_collection_control control
                JOIN namespace ON namespace.id = control.namespace_id
                WHERE namespace.slug = 'skillhub-cn' AND control.paused = FALSE
                """, Integer.class)).isEqualTo(1);
    }

    @Test
    void newDeploymentCreatesRegistryTablesPausedWithNullableIngestionColumns() {
        var fixture = beforeRegistryMigration("registry_upstream_tables");

        migrate(fixture.source(), fixture.schema(), "147");

        assertThat(fixture.jdbc().queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = ? AND table_name LIKE 'registry\\_%' ESCAPE '\\'
                """, String.class, fixture.schema()))
                .containsExactlyInAnyOrder("registry_source", "registry_skill", "registry_sync_task");
        assertThat(fixture.jdbc().queryForObject("""
                SELECT column_default FROM information_schema.columns
                WHERE table_schema = ? AND table_name = 'registry_source' AND column_name = 'status'
                """, String.class, fixture.schema())).contains("PAUSED");
        assertThat(fixture.jdbc().queryForObject("""
                SELECT count(*) FROM registry_source WHERE status <> 'PAUSED'
                """, Integer.class)).isZero();
        assertThat(fixture.jdbc().queryForList("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = ? AND table_name = 'github_sync_package_ingestion'
                  AND column_name IN ('registry_namespace', 'registry_slug', 'registry_version',
                                      'upstream_download_url')
                """, String.class, fixture.schema())).hasSize(4).containsOnly("YES");
        assertThatCode(() -> GithubSyncTaskKind.valueOf("REGISTRY_SYNC"))
                .doesNotThrowAnyException();
    }

    @Test
    void lastTotalColumnArrivesNotNullDefaultingToZero() {
        var fixture = beforeRegistryMigration("registry_source_last_total");

        migrate(fixture.source(), fixture.schema(), "149");

        assertThat(fixture.jdbc().queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = ? AND table_name = 'registry_source' AND column_name = 'last_total'
                """, String.class, fixture.schema())).isEqualTo("NO");
        assertThat(fixture.jdbc().queryForObject("""
                SELECT column_default FROM information_schema.columns
                WHERE table_schema = ? AND table_name = 'registry_source' AND column_name = 'last_total'
                """, String.class, fixture.schema())).contains("0");
        fixture.jdbc().update(
                "INSERT INTO registry_source (base_url) VALUES ('https://api.skillhub.cn')");
        assertThat(fixture.jdbc().queryForObject(
                "SELECT last_total FROM registry_source", Integer.class)).isZero();
    }

    @Test
    void seedsTheSkillhubCnSourcePausedWithV147Defaults() {
        var fixture = beforeRegistryMigration("registry_source_seed");

        migrate(fixture.source(), fixture.schema(), "150");

        // Exactly one production enablement path: the seeded row starts PAUSED so no
        // collection begins until an administrator enables it.
        assertThat(fixture.jdbc().queryForList(
                "SELECT base_url FROM registry_source", String.class))
                .containsExactly("https://api.skillhub.cn");
        assertThat(fixture.jdbc().queryForMap("""
                SELECT status, scan_interval_minutes, batch_pages, last_total
                FROM registry_source WHERE base_url = 'https://api.skillhub.cn'
                """))
                .containsEntry("status", "PAUSED")
                .containsEntry("scan_interval_minutes", 1440)
                .containsEntry("batch_pages", 50)
                .containsEntry("last_total", 0);
    }

    private Fixture beforeRegistryMigration(String schema) {
        var admin = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        admin.execute("CREATE SCHEMA " + schema);
        String url = POSTGRES.getJdbcUrl()
                + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        DataSource source = new DriverManagerDataSource(
                url, POSTGRES.getUsername(), POSTGRES.getPassword());
        migrate(source, schema, "146");
        return new Fixture(schema, source, new JdbcTemplate(source));
    }

    private void migrate(DataSource source, String schema, String target) {
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(target)).load().migrate();
    }

    private record Fixture(String schema, DataSource source, JdbcTemplate jdbc) {}
}
