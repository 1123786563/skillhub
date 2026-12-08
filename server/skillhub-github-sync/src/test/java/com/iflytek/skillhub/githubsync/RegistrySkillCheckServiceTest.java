package com.iflytek.skillhub.githubsync;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistrySkillCheckServiceTest {
    private static final UUID TASK_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final long SOURCE_ID = 7L;
    private static final String NAMESPACE = "@skillhub-cn";
    private static final String SLUG = "pdf-extract";

    private final FakeTaskRepository tasks = new FakeTaskRepository();
    private final InMemorySkillRepository skills = new InMemorySkillRepository();
    private final RegistrySkillCheckService service = new RegistrySkillCheckService(tasks, skills);

    @Test
    void admitSkillWithoutVersion() {
        RegistrySkillPayload payload = new RegistrySkillPayload(NAMESPACE, SLUG,
                "PDF Extract", "Extract pages from PDF files", null, null, "productivity",
                List.of("pdf", "documents", "pdf"), null);

        RegistrySkillCheckService.CheckResult first = service.check(TASK_ID, payload);
        assertThat(first.skip()).as("a skill missing from the baseline is admitted").isFalse();
        assertThat(first.changed()).isTrue();
        assertThat(skills.touchCount).isZero();

        // Identical payload with version=null digests stably (no throw), but a null version has
        // no reliable ingestion signal (ingestion registry_version may be null), so every round
        // re-admits instead of taking the delivered-ingestion shortcut (R8).
        RegistrySkillCheckService.CheckResult second = service.check(TASK_ID, payload);
        assertThat(second.skip()).as("a null version never skips").isFalse();
        assertThat(second.changed()).as("the baseline is not rewritten on a retry round").isFalse();
        assertThat(skills.writes).isEqualTo(1);

        RegistrySkillCheckService.CheckResult third = service.check(TASK_ID, versioned("2.0.0"));
        assertThat(third.skip()).as("a version change re-admits the skill").isFalse();
        assertThat(third.changed()).isTrue();
    }

    @Test
    void deliveredSkillSkipsOnUnchangedDigest() {
        assertThat(service.check(TASK_ID, versioned("1.0.0")).skip()).isFalse();

        skills.deliver(SOURCE_ID, NAMESPACE, SLUG, "1.0.0");

        RegistrySkillCheckService.CheckResult second = service.check(TASK_ID, versioned("1.0.0"));
        assertThat(second.skip()).as("an unchanged digest plus a delivered ingestion skips").isTrue();
        assertThat(second.changed()).isFalse();
        assertThat(skills.touchCount).as("an unchanged delivered skill still refreshes last_seen_at").isEqualTo(1);
        assertThat(skills.touchedId).isEqualTo(1L);
        assertThat(skills.writes).as("the baseline is not rewritten").isEqualTo(1);
    }

    @Test
    void undeliveredSkillIsReadmittedWithoutRewritingBaseline() {
        assertThat(service.check(TASK_ID, versioned("1.0.0")).skip()).isFalse();

        // Last round's download failed (PAYWALLED, NOT_DOWNLOADABLE, delivery error): the digest
        // is unchanged but no ingestion row exists, so the skill must be retried (R8).
        RegistrySkillCheckService.CheckResult retry = service.check(TASK_ID, versioned("1.0.0"));
        assertThat(retry.skip()).as("an undelivered skill is retried").isFalse();
        assertThat(retry.changed()).isFalse();
        assertThat(skills.writes).as("the already-correct baseline is not rewritten").isEqualTo(1);
        assertThat(skills.touchCount).isZero();

        skills.deliver(SOURCE_ID, NAMESPACE, SLUG, "1.0.0");
        assertThat(service.check(TASK_ID, versioned("1.0.0")).skip())
                .as("a later delivery closes the retry loop").isTrue();
    }

    @Test
    void unknownOrIncompleteRequestIsRejected() {
        assertThatThrownBy(() -> service.check(UUID.randomUUID(), versioned("1.0.0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown registry sync task");
        assertThatThrownBy(() -> service.check(TASK_ID, new RegistrySkillPayload(
                " ", SLUG, "PDF Extract", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("namespace and slug are required");
        assertThatThrownBy(() -> service.check(TASK_ID, new RegistrySkillPayload(
                NAMESPACE, null, "PDF Extract", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("namespace and slug are required");
    }

    private static RegistrySkillPayload versioned(String version) {
        return new RegistrySkillPayload(NAMESPACE, SLUG, "PDF Extract", "Extract pages from PDF files",
                null, version, "productivity", List.of("pdf", "documents"), null);
    }

    /** Only findSourceIdByTask matters to this gate; lease lifecycle lives in the repository tests. */
    private static final class FakeTaskRepository implements RegistrySyncTaskRepository {
        @Override
        public Optional<Long> findSourceIdByTask(UUID taskId) {
            return TASK_ID.equals(taskId) ? Optional.of(SOURCE_ID) : Optional.empty();
        }

        @Override
        public void insertBatch(long sourceId, int pageFrom, int pageTo, int pageSize) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RoundSnapshot lastRoundSnapshot(long sourceId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GithubPackageAdmissionResult admitPackage(UUID taskId, long leaseGeneration,
                String leaseTokenHash, String commitSha, String skillPath, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<RegistrySyncTask> claim(GithubSyncTaskKind kind, String workerId,
                String leaseTokenHash, Instant now, Instant expiresAt, String[] capabilities) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Instant> renew(UUID taskId, long leaseGeneration, String leaseTokenHash,
                Instant now, Instant expiresAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean verifyLease(UUID taskId, long leaseGeneration, String leaseTokenHash, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean updateCursor(UUID taskId, long leaseGeneration, String leaseTokenHash,
                int cursorPage, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean complete(UUID taskId, long leaseGeneration, String leaseTokenHash, int lastPage,
                boolean complete, Instant retryAt, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Instant> fail(UUID taskId, long leaseGeneration, String leaseTokenHash,
                String reason, Instant retryAt, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int countInProgress(long sourceId) {
            throw new UnsupportedOperationException();
        }
    }

    /** Mirrors the JDBC semantics: insert or digest change returns true, equal digest touches nothing. */
    private static final class InMemorySkillRepository implements RegistrySkillRepository {
        private final Map<String, RegistrySkill> rows = new HashMap<>();
        private final Set<String> deliveredIngestions = new HashSet<>();
        private long nextId = 1;
        long touchedId = -1;
        int touchCount;
        int writes;

        void deliver(long sourceId, String upstreamNamespace, String slug, String version) {
            deliveredIngestions.add(ingestionKey(sourceId, upstreamNamespace, slug, version));
        }

        @Override
        public boolean existsIngestion(long sourceId, String upstreamNamespace, String slug, String version) {
            return version != null
                    && deliveredIngestions.contains(ingestionKey(sourceId, upstreamNamespace, slug, version));
        }

        @Override
        public boolean upsert(RegistrySkillRecord skill) {
            String key = skill.upstreamNamespace() + "/" + skill.slug();
            String digest = skill.stableDigest();
            RegistrySkill existing = rows.get(key);
            Instant now = Instant.now();
            if (existing == null) {
                rows.put(key, new RegistrySkill(nextId++, skill.sourceId(), skill.upstreamNamespace(),
                        skill.slug(), digest, now, now));
                writes++;
                return true;
            }
            if (!existing.stableDigest().equals(digest)) {
                rows.put(key, new RegistrySkill(existing.id(), existing.sourceId(),
                        existing.upstreamNamespace(), existing.slug(), digest,
                        existing.firstSeenAt(), now));
                writes++;
                return true;
            }
            return false;
        }

        @Override
        public void touch(long id, Instant now) {
            touchCount++;
            touchedId = id;
        }

        @Override
        public Optional<RegistrySkill> findByIdentity(long sourceId, String upstreamNamespace, String slug) {
            return Optional.ofNullable(rows.get(upstreamNamespace + "/" + slug))
                    .filter(skill -> skill.sourceId() == sourceId);
        }

        @Override
        public Optional<RegistrySkill> findNewestBySourceAndSlug(long sourceId, String slug) {
            return rows.values().stream()
                    .filter(skill -> skill.sourceId() == sourceId && skill.slug().equals(slug))
                    .findFirst();
        }

        private String ingestionKey(long sourceId, String upstreamNamespace, String slug, String version) {
            return sourceId + "/" + upstreamNamespace + "/" + slug + "/" + version;
        }
    }
}
