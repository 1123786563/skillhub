package com.iflytek.skillhub.task;

import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.githubsync.RegistrySourceRepository;
import com.iflytek.skillhub.githubsync.RegistrySyncTaskRepository;
import com.iflytek.skillhub.infra.jpa.JdbcGithubSyncCapacityGate;
import com.iflytek.skillhub.repository.GithubSyncManagementQueryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Schedules registry catalog scan rounds: when an ENABLED source has no batch in progress
 * and its scan interval has elapsed, one round of PENDING page-range batches is inserted.
 * Rounds split {@code ceil(lastTotal / pageSize)} pages (the upstream skill count reported by
 * the worker on complete, persisted as registry_source.last_total); a zero snapshot falls
 * back to a single-page probe.
 */
@Component
public class RegistryScanSchedulerTask {
    private static final Logger log = LoggerFactory.getLogger(RegistryScanSchedulerTask.class);
    /** Upstream list page size is fixed at 100 by the skillhub.cn API and the wire contract. */
    static final int PAGE_SIZE = 100;

    private final RegistrySourceRepository sources;
    private final RegistrySyncTaskRepository tasks;
    private final JdbcGithubSyncCapacityGate capacityGate;
    private final GithubSyncManagementQueryRepository management;

    public RegistryScanSchedulerTask(RegistrySourceRepository sources,
                                     RegistrySyncTaskRepository tasks,
                                     JdbcGithubSyncCapacityGate capacityGate,
                                     GithubSyncManagementQueryRepository management) {
        this.sources = sources;
        this.tasks = tasks;
        this.capacityGate = capacityGate;
        this.management = management;
    }

    @Scheduled(fixedDelayString = "${skillhub.github-sync.registry-scheduler-interval-ms:60000}")
    public void scheduleScanRounds() {
        for (RegistrySource source : sources.findEnabled()) {
            int batches = scheduleRound(source);
            if (batches > 0) {
                log.info("Scheduled {} registry scan batch(es) for source {}", batches, source.id());
            }
        }
    }

    private int scheduleRound(RegistrySource source) {
        if (tasks.countInProgress(source.id()) > 0) {
            return 0;
        }
        RegistrySyncTaskRepository.RoundSnapshot lastRound = tasks.lastRoundSnapshot(source.id());
        Instant now = Instant.now();
        if (lastRound.startedAt() != null
                && lastRound.startedAt().isAfter(now.minus(Duration.ofMinutes(source.scanIntervalMinutes())))) {
            return 0;
        }
        if (!capacityGate.allowsFullAcquisition(management.registryCatalogNamespaceId(), now)) {
            return 0;
        }
        // lastTotal is the upstream skill count reported by the worker on complete (0 = unknown → probe).
        int totalPages = source.lastTotal() > 0
                ? (source.lastTotal() + PAGE_SIZE - 1) / PAGE_SIZE : 1;
        int batches = 0;
        for (int pageFrom = 1; pageFrom <= totalPages; pageFrom += source.batchPages()) {
            tasks.insertBatch(source.id(), pageFrom,
                    Math.min(pageFrom + source.batchPages() - 1, totalPages), PAGE_SIZE);
            batches++;
        }
        return batches;
    }
}
