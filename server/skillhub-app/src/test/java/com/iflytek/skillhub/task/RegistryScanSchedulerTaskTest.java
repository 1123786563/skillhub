package com.iflytek.skillhub.task;

import com.iflytek.skillhub.githubsync.GithubPackageAdmissionResult;
import com.iflytek.skillhub.githubsync.GithubSyncTaskKind;
import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.githubsync.RegistrySourceRepository;
import com.iflytek.skillhub.githubsync.RegistrySyncTask;
import com.iflytek.skillhub.githubsync.RegistrySyncTaskRepository;
import com.iflytek.skillhub.infra.jpa.JdbcGithubSyncCapacityGate;
import com.iflytek.skillhub.repository.GithubSyncManagementQueryRepository;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Plain unit test: the scheduler decision logic is pure, collaborators are fakes. */
class RegistryScanSchedulerTaskTest {
    private final FakeSourceRepository sources = new FakeSourceRepository();
    private final FakeTaskRepository tasks = new FakeTaskRepository();
    private final MutableCapacityGate capacityGate = new MutableCapacityGate(true);

    private final RegistryScanSchedulerTask scheduler = new RegistryScanSchedulerTask(
            sources, tasks, capacityGate, new FixedNamespaceManagement());

    @Test
    void pausedSourceIsNotScheduled() {
        sources.add(source(1, "PAUSED", 257566));

        scheduler.scheduleScanRounds();

        assertThat(tasks.inserted).isEmpty();
    }

    @Test
    void firstRoundSendsASinglePageProbe() {
        sources.add(source(1, "ENABLED", 0));
        tasks.snapshot = new RegistrySyncTaskRepository.RoundSnapshot(0, null);

        scheduler.scheduleScanRounds();

        assertThat(tasks.inserted).containsExactly(new Batch(1, 1, 1, 100));
    }

    @Test
    void smallCatalogFitsOneClampedBatch() {
        sources.add(source(1, "ENABLED", 300));
        tasks.snapshot = new RegistrySyncTaskRepository.RoundSnapshot(0,
                Instant.now().minus(Duration.ofMinutes(2000)));

        scheduler.scheduleScanRounds();

        // 300 skills -> ceil(300/100) = 3 pages -> one batch, page_to clamped to the last real page.
        assertThat(tasks.inserted).containsExactly(new Batch(1, 1, 3, 100));
    }

    @Test
    void fullCatalogSplitsIntoFiftyPageBatches() {
        sources.add(source(1, "ENABLED", 257566));
        tasks.snapshot = new RegistrySyncTaskRepository.RoundSnapshot(0,
                Instant.now().minus(Duration.ofMinutes(2000)));

        scheduler.scheduleScanRounds();

        assertThat(tasks.inserted).hasSize(52);
        assertThat(tasks.inserted.getFirst()).isEqualTo(new Batch(1, 1, 50, 100));
        assertThat(tasks.inserted.getLast()).isEqualTo(new Batch(1, 2551, 2576, 100));
    }

    @Test
    void inFlightRoundBlocksNewBatches() {
        sources.add(source(1, "ENABLED", 257566));
        tasks.snapshot = new RegistrySyncTaskRepository.RoundSnapshot(0,
                Instant.now().minus(Duration.ofMinutes(2000)));
        tasks.inProgress = 1;

        scheduler.scheduleScanRounds();

        assertThat(tasks.inserted).isEmpty();
    }

    @Test
    void auditBackpressureBlocksNewBatches() {
        sources.add(source(1, "ENABLED", 257566));
        tasks.snapshot = new RegistrySyncTaskRepository.RoundSnapshot(0,
                Instant.now().minus(Duration.ofMinutes(2000)));
        capacityGate.allow = false;

        scheduler.scheduleScanRounds();

        assertThat(tasks.inserted).isEmpty();
    }

    @Test
    void scanIntervalNotElapsedBlocksNewRound() {
        sources.add(source(1, "ENABLED", 257566));
        tasks.snapshot = new RegistrySyncTaskRepository.RoundSnapshot(0, Instant.now());

        scheduler.scheduleScanRounds();

        assertThat(tasks.inserted).isEmpty();
    }

    private RegistrySource source(long id, String status, int lastTotal) {
        return new RegistrySource(id, "https://api.skillhub.cn", status, 1440, 50, lastTotal,
                Instant.EPOCH, Instant.EPOCH);
    }

    private record Batch(long sourceId, int pageFrom, int pageTo, int pageSize) {}

    private static final class FakeSourceRepository implements RegistrySourceRepository {
        private final List<RegistrySource> all = new ArrayList<>();

        void add(RegistrySource source) {
            all.add(source);
        }

        @Override
        public List<RegistrySource> findEnabled() {
            return all.stream().filter(source -> "ENABLED".equals(source.status())).toList();
        }

        @Override
        public List<RegistrySource> findAll() {
            return List.copyOf(all);
        }

        @Override
        public Optional<RegistrySource> findById(long sourceId) {
            return all.stream().filter(source -> source.id() == sourceId).findFirst();
        }

        @Override
        public boolean updateStatus(long sourceId, String status) {
            return true;
        }

        @Override
        public boolean recordLastTotal(long sourceId, int lastTotal) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeTaskRepository implements RegistrySyncTaskRepository {
        private final List<Batch> inserted = new ArrayList<>();
        private int inProgress;
        private RoundSnapshot snapshot = new RoundSnapshot(0, null);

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
        public boolean complete(UUID taskId, long leaseGeneration, String leaseTokenHash,
                int lastPage, boolean complete, Instant retryAt, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Instant> fail(UUID taskId, long leaseGeneration, String leaseTokenHash,
                String reason, Instant retryAt, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int countInProgress(long sourceId) {
            return inProgress;
        }

        @Override
        public void insertBatch(long sourceId, int pageFrom, int pageTo, int pageSize) {
            inserted.add(new Batch(sourceId, pageFrom, pageTo, pageSize));
        }

        @Override
        public RoundSnapshot lastRoundSnapshot(long sourceId) {
            return snapshot;
        }

        @Override
        public Optional<Long> findSourceIdByTask(UUID taskId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GithubPackageAdmissionResult admitPackage(UUID taskId, long leaseGeneration,
                String leaseTokenHash, String commitSha, String skillPath, Instant now) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class MutableCapacityGate extends JdbcGithubSyncCapacityGate {
        private boolean allow;

        private MutableCapacityGate(boolean allow) {
            super(null);
            this.allow = allow;
        }

        @Override
        public boolean allowsFullAcquisition(long namespaceId, Instant now) {
            return allow;
        }
    }

    private static final class FixedNamespaceManagement extends GithubSyncManagementQueryRepository {
        private FixedNamespaceManagement() {
            super(null, null, null);
        }

        @Override
        public long registryCatalogNamespaceId() {
            return 7L;
        }
    }
}
