package com.iflytek.skillhub.infra.jpa;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.githubsync.RegistrySkill;
import com.iflytek.skillhub.githubsync.RegistrySkillRecord;
import com.iflytek.skillhub.githubsync.RegistrySkillRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class JdbcRegistrySkillRepository implements RegistrySkillRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public JdbcRegistrySkillRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean upsert(RegistrySkillRecord skill) {
        String tagsJson;
        try {
            tagsJson = objectMapper.writeValueAsString(skill.tags());
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize registry skill tags", exception);
        }
        // A returning row means insert or digest change; a digest-equal conflict updates nothing.
        Boolean changed = jdbc.query("""
                INSERT INTO registry_skill
                    (source_id, upstream_namespace, slug, name, description, description_zh,
                     version, category, tags_json, raw_json, stable_digest)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)
                ON CONFLICT (source_id, upstream_namespace, slug) DO UPDATE SET
                    name = EXCLUDED.name, description = EXCLUDED.description,
                    description_zh = EXCLUDED.description_zh, version = EXCLUDED.version,
                    category = EXCLUDED.category, tags_json = EXCLUDED.tags_json,
                    raw_json = EXCLUDED.raw_json, stable_digest = EXCLUDED.stable_digest,
                    last_seen_at = CURRENT_TIMESTAMP
                WHERE registry_skill.stable_digest <> EXCLUDED.stable_digest
                RETURNING TRUE
                """, result -> result.next() ? Boolean.TRUE : null,
                skill.sourceId(), skill.upstreamNamespace(), skill.slug(), skill.name(),
                skill.description(), skill.descriptionZh(), skill.version(), skill.category(),
                tagsJson, skill.rawJson(), skill.stableDigest());
        return Boolean.TRUE.equals(changed);
    }

    @Override
    public void touch(long id, Instant now) {
        jdbc.update("UPDATE registry_skill SET last_seen_at = ? WHERE id = ?",
                Timestamp.from(now), id);
    }

    @Override
    public Optional<RegistrySkill> findByIdentity(long sourceId, String upstreamNamespace, String slug) {
        List<RegistrySkill> found = jdbc.query("""
                SELECT id, source_id, upstream_namespace, slug, stable_digest,
                       first_seen_at, last_seen_at
                FROM registry_skill
                WHERE source_id = ? AND upstream_namespace = ? AND slug = ?
                """, (result, row) -> new RegistrySkill(
                result.getLong("id"),
                result.getLong("source_id"),
                result.getString("upstream_namespace"),
                result.getString("slug"),
                result.getString("stable_digest"),
                result.getTimestamp("first_seen_at").toInstant(),
                result.getTimestamp("last_seen_at").toInstant()),
                sourceId, upstreamNamespace, slug);
        return found.stream().findFirst();
    }

    @Override
    public Optional<RegistrySkill> findNewestBySourceAndSlug(long sourceId, String slug) {
        List<RegistrySkill> found = jdbc.query("""
                SELECT id, source_id, upstream_namespace, slug, stable_digest,
                       first_seen_at, last_seen_at
                FROM registry_skill
                WHERE source_id = ? AND slug = ?
                ORDER BY last_seen_at DESC, id DESC
                LIMIT 1
                """, (result, row) -> new RegistrySkill(
                result.getLong("id"),
                result.getLong("source_id"),
                result.getString("upstream_namespace"),
                result.getString("slug"),
                result.getString("stable_digest"),
                result.getTimestamp("first_seen_at").toInstant(),
                result.getTimestamp("last_seen_at").toInstant()),
                sourceId, slug);
        return found.stream().findFirst();
    }

    @Override
    public boolean existsIngestion(long sourceId, String upstreamNamespace, String slug, String version) {
        // Registry deliveries key ingestion rows by the sentinel repository_id (the source id);
        // GitHub-task rows carry NULL registry_* columns and can never match.
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM github_sync_package_ingestion
                               WHERE repository_id = ? AND registry_namespace = ?
                                 AND registry_slug = ? AND registry_version = ?)
                """, Boolean.class, sourceId, upstreamNamespace, slug, version);
        return Boolean.TRUE.equals(exists);
    }
}
