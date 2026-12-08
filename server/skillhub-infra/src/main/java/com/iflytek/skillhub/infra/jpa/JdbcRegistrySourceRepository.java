package com.iflytek.skillhub.infra.jpa;

import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.githubsync.RegistrySourceRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class JdbcRegistrySourceRepository implements RegistrySourceRepository {
    private final JdbcTemplate jdbc;

    public JdbcRegistrySourceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<RegistrySource> findEnabled() {
        return jdbc.query("""
                SELECT id, base_url, status, scan_interval_minutes, batch_pages,
                       created_at, updated_at
                FROM registry_source WHERE status = 'ENABLED' ORDER BY id
                """, this::mapSource);
    }

    @Override
    public List<RegistrySource> findAll() {
        return jdbc.query("""
                SELECT id, base_url, status, scan_interval_minutes, batch_pages,
                       created_at, updated_at
                FROM registry_source ORDER BY id
                """, this::mapSource);
    }

    private RegistrySource mapSource(java.sql.ResultSet result, int row) throws java.sql.SQLException {
        return new RegistrySource(
                result.getLong("id"),
                result.getString("base_url"),
                result.getString("status"),
                result.getInt("scan_interval_minutes"),
                result.getInt("batch_pages"),
                result.getTimestamp("created_at").toInstant(),
                result.getTimestamp("updated_at").toInstant());
    }

    @Override
    public java.util.Optional<RegistrySource> findById(long sourceId) {
        List<RegistrySource> found = jdbc.query("""
                SELECT id, base_url, status, scan_interval_minutes, batch_pages,
                       created_at, updated_at
                FROM registry_source WHERE id = ?
                """, (result, row) -> new RegistrySource(
                result.getLong("id"),
                result.getString("base_url"),
                result.getString("status"),
                result.getInt("scan_interval_minutes"),
                result.getInt("batch_pages"),
                result.getTimestamp("created_at").toInstant(),
                result.getTimestamp("updated_at").toInstant()),
                sourceId);
        return found.stream().findFirst();
    }

    @Override
    public boolean updateStatus(long sourceId, String status) {
        return jdbc.update("UPDATE registry_source SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                status, sourceId) == 1;
    }
}
