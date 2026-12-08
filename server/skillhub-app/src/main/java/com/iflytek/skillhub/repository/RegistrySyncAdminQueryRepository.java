package com.iflytek.skillhub.repository;

import com.iflytek.skillhub.dto.RegistryScanProgressResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Per-source registry scan progress projection for the admin API. */
@Repository
public class RegistrySyncAdminQueryRepository {
    private final JdbcTemplate jdbc;

    public RegistrySyncAdminQueryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Per-source scan progress. Page coverage and the completed count describe the latest
     * round only: the scheduler always starts a round with a page_from = 1 batch and never
     * interleaves rounds, so that batch's creation time is the round boundary. in_progress
     * counts open batches of any round, so a stale unfinished window is never hidden.
     */
    @Transactional(readOnly = true)
    public List<RegistryScanProgressResponse> scanProgress() {
        return jdbc.query("""
                SELECT source.id, source.base_url, source.status,
                       COALESCE(coverage.total_pages, 0) AS total_pages,
                       COALESCE(open_batches.open, 0) AS in_progress,
                       COALESCE(coverage.completed, 0) AS completed
                FROM registry_source source
                LEFT JOIN (
                    SELECT task.source_id,
                           MAX(task.page_to) AS total_pages,
                           COUNT(*) FILTER (WHERE task.status = 'ACQUISITION_COMPLETE') AS completed
                    FROM registry_sync_task task
                    JOIN (
                        SELECT source_id, MAX(created_at) AS round_started_at
                        FROM registry_sync_task WHERE page_from = 1 GROUP BY source_id
                    ) latest ON latest.source_id = task.source_id
                            AND task.created_at >= latest.round_started_at
                    GROUP BY task.source_id
                ) coverage ON coverage.source_id = source.id
                LEFT JOIN (
                    SELECT source_id, COUNT(*) AS open
                    FROM registry_sync_task
                    WHERE status IN ('PENDING', 'LEASED', 'RETRY_WAIT')
                    GROUP BY source_id
                ) open_batches ON open_batches.source_id = source.id
                ORDER BY source.id
                """, (result, row) -> new RegistryScanProgressResponse(
                result.getLong("id"),
                result.getString("base_url"),
                result.getString("status"),
                result.getInt("total_pages"),
                result.getInt("in_progress"),
                result.getInt("completed")));
    }
}
