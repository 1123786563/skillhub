package com.iflytek.skillhub.service;

import com.iflytek.skillhub.githubsync.RegistryPackageProvenance;
import com.iflytek.skillhub.githubsync.RegistrySkill;
import com.iflytek.skillhub.githubsync.RegistrySkillPayload;
import com.iflytek.skillhub.githubsync.RegistrySkillRepository;
import com.iflytek.skillhub.githubsync.RegistrySkillCheckService;
import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.githubsync.RegistrySourceRepository;
import com.iflytek.skillhub.githubsync.RegistrySyncLeaseService;
import com.iflytek.skillhub.githubsync.RegistrySyncTaskRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Application entry for REGISTRY_SYNC workers: credential-free claims, the lease-guarded skill
 * diff gate, and the ingestion provenance derived from the registry source configuration.
 */
@Service
public class RegistrySyncLeaseAppService {
    private final RegistrySyncLeaseService leases;
    private final RegistrySyncTaskRepository tasks;
    private final RegistrySourceRepository sources;
    private final RegistrySkillRepository skills;

    public RegistrySyncLeaseAppService(RegistrySyncLeaseService leases,
                                       RegistrySyncTaskRepository tasks,
                                       RegistrySourceRepository sources,
                                       RegistrySkillRepository skills) {
        this.leases = leases;
        this.tasks = tasks;
        this.sources = sources;
        this.skills = skills;
    }

    @Transactional
    public Optional<RegistrySyncLeaseService.Leased> claim(String workerId, List<String> capabilities) {
        return leases.claim(workerId, capabilities == null ? List.of() : capabilities);
    }

    @Transactional
    public Optional<RegistrySkillCheckService.CheckResult> checkSkill(UUID taskId, long generation,
                                                                     String token, RegistrySkillPayload payload) {
        return leases.checkSkill(taskId, generation, token, payload);
    }

    /**
     * Resolves the registry audit coordinates for a package report: the namespace comes from the
     * baseline the worker checked in earlier, the download endpoint from the source's baseUrl.
     *
     * @return empty when the task is not a REGISTRY_SYNC task (GitHub reports stay unchanged)
     */
    public Optional<RegistryPackageProvenance> provenanceFor(UUID taskId, String skillPath, String sourceVersion) {
        return tasks.findSourceIdByTask(taskId).flatMap(sourceId -> {
            Optional<RegistrySkill> baseline = skills.findNewestBySourceAndSlug(sourceId, skillPath);
            Optional<RegistrySource> source = sources.findById(sourceId);
            if (source.isEmpty()) {
                return Optional.empty();
            }
            String namespace = baseline.map(RegistrySkill::upstreamNamespace).orElse(null);
            return Optional.of(new RegistryPackageProvenance(
                    namespace,
                    skillPath,
                    sourceVersion,
                    namespace == null ? null : RegistryPackageProvenance.downloadUrl(
                            source.orElseThrow().baseUrl(), namespace, skillPath)));
        });
    }
}
