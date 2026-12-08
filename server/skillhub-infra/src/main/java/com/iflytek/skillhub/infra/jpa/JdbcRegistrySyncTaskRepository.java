package com.iflytek.skillhub.infra.jpa;

import com.iflytek.skillhub.githubsync.GithubPackageAdmissionResult;
import com.iflytek.skillhub.githubsync.GithubSyncTaskKind;
import com.iflytek.skillhub.githubsync.RegistrySyncTask;
import com.iflytek.skillhub.githubsync.RegistrySyncTaskRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Registry claims require PostgreSQL's SKIP LOCKED and a single UPDATE/RETURNING statement, like
 * {@link JdbcGithubSyncTaskRepository}: a read followed by a save would let two application
 * instances lease the same batch.
 */
@Repository
public class JdbcRegistrySyncTaskRepository implements RegistrySyncTaskRepository {
    /**
     * First phase maps every registry source to the fixed skillhub-cn catalog namespace
     * (registry_source has no namespace column), so platform pause joins that namespace.
     */
    private static final String CLAIM_SQL = """
            WITH picked AS (
                SELECT candidate.id, source.base_url, capability.required_capabilities,
                       platform.version AS platform_control_version
                FROM registry_sync_task candidate
                JOIN registry_source source ON source.id = candidate.source_id
                JOIN namespace catalog ON catalog.slug = 'skillhub-cn'
                LEFT JOIN github_platform_collection_control platform ON platform.namespace_id = catalog.id
                CROSS JOIN LATERAL (SELECT ARRAY['registry-sync/v1'] || CASE
                    WHEN platform.namespace_id IS NOT NULL
                        THEN ARRAY['platform-pause/v1'] ELSE ARRAY[]::text[] END AS required_capabilities) capability
                WHERE source.status <> 'PAUSED'
                  AND (platform.namespace_id IS NULL OR NOT platform.paused)
                  AND ((candidate.status = 'PENDING')
                       OR (candidate.status = 'RETRY_WAIT'
                           AND (candidate.retry_at IS NULL OR candidate.retry_at <= ?))
                       OR (candidate.status = 'LEASED' AND candidate.lease_expires_at <= ?))
                  AND capability.required_capabilities <@ ?::text[]
                ORDER BY candidate.created_at, candidate.id
                LIMIT 1 FOR UPDATE OF candidate SKIP LOCKED
            )
            UPDATE registry_sync_task AS task
            SET status = 'LEASED',
                lease_generation = COALESCE(task.lease_generation, 0) + 1,
                lease_token_hash = ?,
                lease_expires_at = ?,
                worker_id = ?,
                updated_at = ?
            FROM picked
            WHERE task.id = picked.id
            RETURNING task.id, task.source_id, picked.base_url,
                      task.page_from, task.page_to, task.page_size, task.cursor_page,
                      task.lease_generation, task.lease_expires_at,
                      picked.required_capabilities, picked.platform_control_version
            """;

    private static final String RENEW_SQL = """
            UPDATE registry_sync_task
            SET lease_expires_at = ?, updated_at = ?
            WHERE id = ? AND status = 'LEASED' AND lease_generation = ? AND lease_token_hash = ?
                  AND lease_expires_at > ?
            RETURNING lease_expires_at
            """;

    private static final String VERIFY_LEASE_SQL = """
            SELECT 1 FROM registry_sync_task
            WHERE id = ? AND status = 'LEASED' AND lease_generation = ? AND lease_token_hash = ?
              AND lease_expires_at > ?
            """;

    private static final String UPDATE_CURSOR_SQL = """
            UPDATE registry_sync_task
            SET cursor_page = ?, updated_at = ?
            WHERE id = ? AND status = 'LEASED' AND lease_generation = ? AND lease_token_hash = ?
                  AND lease_expires_at > ?
            """;

    private static final String COMPLETE_SQL = """
            UPDATE registry_sync_task
            SET cursor_page = ?,
                status = CASE WHEN ?::boolean THEN 'ACQUISITION_COMPLETE' ELSE 'RETRY_WAIT' END,
                retry_at = CASE WHEN ?::boolean THEN NULL ELSE ?::timestamptz END,
                failure_reason = NULL,
                lease_token_hash = NULL, lease_expires_at = NULL, worker_id = NULL,
                updated_at = ?
            WHERE id = ? AND status = 'LEASED' AND lease_generation = ? AND lease_token_hash = ?
                  AND lease_expires_at > ?
            """;

    private static final String FAIL_SQL = """
            UPDATE registry_sync_task
            SET status = 'RETRY_WAIT', failure_reason = ?, retry_at = ?,
                lease_token_hash = NULL, lease_expires_at = NULL, worker_id = NULL,
                updated_at = ?
            WHERE id = ? AND status = 'LEASED' AND lease_generation = ? AND lease_token_hash = ?
                  AND lease_expires_at > ?
            RETURNING retry_at
            """;

    private final JdbcTemplate jdbc;

    public JdbcRegistrySyncTaskRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<RegistrySyncTask> claim(GithubSyncTaskKind kind, String workerId, String leaseTokenHash,
                                            Instant now, Instant expiresAt, String[] capabilities) {
        if (kind != GithubSyncTaskKind.REGISTRY_SYNC) {
            throw new IllegalArgumentException("Registry sync tasks only exist for kind REGISTRY_SYNC");
        }
        return jdbc.query(connection -> {
            var statement = connection.prepareStatement(CLAIM_SQL);
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setArray(3, connection.createArrayOf("text", capabilities));
            statement.setString(4, leaseTokenHash);
            statement.setTimestamp(5, Timestamp.from(expiresAt));
            statement.setString(6, workerId);
            statement.setTimestamp(7, Timestamp.from(now));
            return statement;
        }, result -> result.next() ? Optional.of(mapLease(result)) : Optional.empty());
    }

    @Override
    public Optional<Instant> renew(UUID taskId, long leaseGeneration, String leaseTokenHash,
                                   Instant now, Instant expiresAt) {
        return jdbc.query(connection -> {
            var statement = connection.prepareStatement(RENEW_SQL);
            statement.setTimestamp(1, Timestamp.from(expiresAt));
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setObject(3, taskId);
            statement.setLong(4, leaseGeneration);
            statement.setString(5, leaseTokenHash);
            statement.setTimestamp(6, Timestamp.from(now));
            return statement;
        }, result -> result.next()
                ? Optional.of(result.getTimestamp("lease_expires_at").toInstant())
                : Optional.empty());
    }

    @Override
    public boolean verifyLease(UUID taskId, long leaseGeneration, String leaseTokenHash, Instant now) {
        Boolean present = jdbc.query(VERIFY_LEASE_SQL,
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) result -> result.next(),
                taskId, leaseGeneration, leaseTokenHash, Timestamp.from(now));
        return Boolean.TRUE.equals(present);
    }

    @Override
    public boolean updateCursor(UUID taskId, long leaseGeneration, String leaseTokenHash,
                                int cursorPage, Instant now) {
        return jdbc.update(UPDATE_CURSOR_SQL, cursorPage, Timestamp.from(now), taskId,
                leaseGeneration, leaseTokenHash, Timestamp.from(now)) == 1;
    }

    @Override
    public boolean complete(UUID taskId, long leaseGeneration, String leaseTokenHash, int lastPage,
                            boolean complete, Instant retryAt, Instant now) {
        return jdbc.update(COMPLETE_SQL, lastPage, complete, complete, Timestamp.from(retryAt),
                Timestamp.from(now), taskId, leaseGeneration, leaseTokenHash, Timestamp.from(now)) == 1;
    }

    @Override
    public Optional<Instant> fail(UUID taskId, long leaseGeneration, String leaseTokenHash,
                                  String reason, Instant retryAt, Instant now) {
        return jdbc.query(connection -> {
            var statement = connection.prepareStatement(FAIL_SQL);
            statement.setString(1, reason);
            statement.setTimestamp(2, Timestamp.from(retryAt));
            statement.setTimestamp(3, Timestamp.from(now));
            statement.setObject(4, taskId);
            statement.setLong(5, leaseGeneration);
            statement.setString(6, leaseTokenHash);
            statement.setTimestamp(7, Timestamp.from(now));
            return statement;
        }, result -> result.next()
                ? Optional.of(result.getTimestamp("retry_at").toInstant())
                : Optional.empty());
    }

    @Override
    public int countInProgress(long sourceId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM registry_sync_task
                WHERE source_id = ? AND status IN ('PENDING', 'LEASED', 'RETRY_WAIT')
                """, Integer.class, sourceId);
        return count == null ? 0 : count;
    }

    @Override
    public void insertBatch(long sourceId, int pageFrom, int pageTo, int pageSize) {
        if (pageFrom < 1 || pageTo < pageFrom || pageSize < 1) {
            throw new IllegalArgumentException("Registry scan batch must be a positive page range");
        }
        jdbc.update("""
                INSERT INTO registry_sync_task (id, source_id, page_from, page_to, page_size, status)
                VALUES (?, ?, ?, ?, ?, 'PENDING')
                """, UUID.randomUUID(), sourceId, pageFrom, pageTo, pageSize);
    }

    @Override
    public RoundSnapshot lastRoundSnapshot(long sourceId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(MAX(page_to), 0) AS total_pages, MAX(created_at) AS started_at
                FROM registry_sync_task WHERE source_id = ?
                """, (result, row) -> new RoundSnapshot(result.getInt("total_pages"),
                result.getTimestamp("started_at") == null
                        ? null : result.getTimestamp("started_at").toInstant()), sourceId);
    }

    @Override
    public Optional<Long> findSourceIdByTask(UUID taskId) {
        return jdbc.query("SELECT source_id FROM registry_sync_task WHERE id = ?",
                result -> result.next() ? Optional.of(result.getLong(1)) : Optional.empty(), taskId);
    }

    private static final String ADMIT_LOCK_SQL = """
            SELECT task.source_id, catalog.id AS namespace_id,
                   (platform.namespace_id IS NOT NULL AND platform.paused) AS paused
            FROM registry_sync_task task
            JOIN namespace catalog ON catalog.slug = 'skillhub-cn'
            LEFT JOIN github_platform_collection_control platform ON platform.namespace_id = catalog.id
            WHERE task.id = ? AND task.status = 'LEASED' AND task.lease_generation = ?
              AND task.lease_token_hash = ? AND task.lease_expires_at > ?
            FOR UPDATE OF task
            """;

    @Override
    @Transactional
    public GithubPackageAdmissionResult admitPackage(UUID taskId, long leaseGeneration,
            String leaseTokenHash, String commitSha, String skillPath, Instant now) {
        RegistryAdmission admission = jdbc.query(connection -> {
            var statement = connection.prepareStatement(ADMIT_LOCK_SQL);
            statement.setObject(1, taskId);
            statement.setLong(2, leaseGeneration);
            statement.setString(3, leaseTokenHash);
            statement.setTimestamp(4, Timestamp.from(now));
            return statement;
        }, result -> result.next() ? new RegistryAdmission(result.getLong("source_id"),
                result.getLong("namespace_id"), result.getBoolean("paused")) : null);
        if (admission == null) {
            return GithubPackageAdmissionResult.rejected(GithubPackageAdmissionResult.Status.LEASE_STALE);
        }
        if (admission.paused()) {
            return GithubPackageAdmissionResult.rejected(GithubPackageAdmissionResult.Status.BACKPRESSURE_ACTIVE);
        }
        UUID previous = jdbc.query("""
                SELECT id FROM github_sync_package_admission
                WHERE task_id = ? AND lease_generation = ? AND commit_sha = ? AND skill_path = ?
                """, statement -> {
            statement.setObject(1, taskId);
            statement.setLong(2, leaseGeneration);
            statement.setString(3, commitSha);
            statement.setString(4, skillPath);
        }, result -> result.next() ? result.getObject("id", UUID.class) : null);
        if (previous != null) {
            return new GithubPackageAdmissionResult(GithubPackageAdmissionResult.Status.ADMITTED, previous);
        }
        UUID admissionId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO github_sync_package_admission
                    (id, task_id, namespace_id, repository_id, commit_sha, skill_path, lease_generation)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, admissionId, taskId, admission.namespaceId(), admission.sourceId(),
                commitSha, skillPath, leaseGeneration);
        return new GithubPackageAdmissionResult(GithubPackageAdmissionResult.Status.ADMITTED, admissionId);
    }

    private record RegistryAdmission(long sourceId, long namespaceId, boolean paused) {}

    private RegistrySyncTask mapLease(ResultSet result) throws SQLException {
        return new RegistrySyncTask(
                result.getObject("id", UUID.class),
                result.getLong("source_id"),
                result.getString("base_url"),
                (Integer) result.getObject("page_from"),
                (Integer) result.getObject("page_to"),
                result.getInt("page_size"),
                (Integer) result.getObject("cursor_page"),
                result.getLong("lease_generation"),
                result.getTimestamp("lease_expires_at").toInstant(),
                List.of((String[]) result.getArray("required_capabilities").getArray()),
                result.getObject("platform_control_version", Long.class));
    }
}
