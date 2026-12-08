package com.iflytek.skillhub.githubsync;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistrySkillCheckServiceTest {
    private static final UUID TASK_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final long SOURCE_ID = 7L;

    private final FakeTaskRepository tasks = new FakeTaskRepository();
    private final InMemorySkillRepository skills = new InMemorySkillRepository();
    private final RegistrySkillCheckService service = new RegistrySkillCheckService(tasks, skills);

    @Test
    void admitSkillWithoutVersion() {
        RegistrySkillPayload payload = new RegistrySkillPayload("@skillhub-cn", "pdf-extract",
                "PDF Extract", "Extract pages from PDF files", null, null, "productivity",
                List.of("pdf", "documents", "pdf"), null);

        RegistrySkillCheckService.CheckResult first = service.check(TASK_ID, payload);
        assertThat(first.skip()).as("a skill missing from the baseline is admitted").isFalse();
        assertThat(first.changed()).isTrue();
        assertThat(skills.touchCount).isZero();

        // Identical payload with version=null must digest stably: no throw, baseline hit.
        RegistrySkillCheckService.CheckResult second = service.check(TASK_ID, payload);
        assertThat(second.skip()).as("an identical second check skips the download").isTrue();
        assertThat(second.changed()).isFalse();
        assertThat(skills.touchCount).as("an unchanged skill still refreshes last_seen_at").isEqualTo(1);
        assertThat(skills.touchedId).isEqualTo(1L);

        RegistrySkillCheckService.CheckResult third = service.check(TASK_ID, new RegistrySkillPayload(
                "@skillhub-cn", "pdf-extract", "PDF Extract", "Extract pages from PDF files",
                null, "2.0.0", "productivity", List.of("pdf", "documents"), null));
        assertThat(third.skip()).as("a version change re-admits the skill").isFalse();
        assertThat(third.changed()).isTrue();
        assertThat(skills.touchCount).isEqualTo(1);
    }

    @Test
    void unknownOrIncompleteRequestIsRejected() {
        assertThatThrownBy(() -> service.check(UUID.randomUUID(), new RegistrySkillPayload(
                "@skillhub-cn", "pdf-extract", "PDF Extract", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown registry sync task");
        assertThatThrownBy(() -> service.check(TASK_ID, new RegistrySkillPayload(
                " ", "pdf-extract", "PDF Extract", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("namespace and slug are required");
        assertThatThrownBy(() -> service.check(TASK_ID, new RegistrySkillPayload(
                "@skillhub-cn", null, "PDF Extract", null, null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("namespace and slug are required");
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
        private long nextId = 1;
        long touchedId = -1;
        int touchCount;

        @Override
        public boolean upsert(RegistrySkillRecord skill) {
            String key = skill.upstreamNamespace() + "/" + skill.slug();
            String digest = skill.stableDigest();
            RegistrySkill existing = rows.get(key);
            Instant now = Instant.now();
            if (existing == null) {
                rows.put(key, new RegistrySkill(nextId++, skill.sourceId(), skill.upstreamNamespace(),
                        skill.slug(), digest, now, now));
                return true;
            }
            if (!existing.stableDigest().equals(digest)) {
                rows.put(key, new RegistrySkill(existing.id(), existing.sourceId(),
                        existing.upstreamNamespace(), existing.slug(), digest,
                        existing.firstSeenAt(), now));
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
    }
}
