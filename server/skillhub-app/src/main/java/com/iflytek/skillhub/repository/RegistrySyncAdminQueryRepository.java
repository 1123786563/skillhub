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

    @Transactional(readOnly = true)
    public List<RegistryScanProgressResponse> scanProgress() {
        return jdbc.query("""
                SELECT source.id, source.base_url, source.status,
                       COALESCE(coverage.total_pages, 0) AS total_pages,
                       COALESCE(coverage.in_progress, 0) AS in_progress,
                       COALESCE(coverage.completed, 0) AS completed
                FROM registry_source source
                LEFT JOIN (
                    SELECT source_id,
                           MAX(page_to) AS total_pages,
                           COUNT(*) FILTER (WHERE status IN ('PENDING', 'LEASED', 'RETRY_WAIT')) AS in_progress,
                           COUNT(*) FILTER (WHERE status = 'ACQUISITION_COMPLETE') AS completed
                    FROM registry_sync_task
                    GROUP BY source_id
                ) coverage ON coverage.source_id = source.id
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
