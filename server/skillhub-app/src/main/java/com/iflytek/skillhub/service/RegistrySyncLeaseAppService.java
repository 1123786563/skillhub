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
     * Coordinates are only produced as a complete set — an unresolvable baseline or source row
     * yields {@link Kind#UNRESOLVED} so the caller rejects the report and the next round's skill
     * check re-creates the baseline; a package without upstream audit coordinates never enters
     * the publication flow.
     */
    public RegistryProvenanceResolution provenanceFor(UUID taskId, String skillPath, String sourceVersion) {
        return tasks.findSourceIdByTask(taskId)
                .map(sourceId -> resolve(sourceId, skillPath, sourceVersion))
                .orElse(RegistryProvenanceResolution.notRegistry());
    }

    private RegistryProvenanceResolution resolve(long sourceId, String skillPath, String sourceVersion) {
        String namespace = skills.findNewestBySourceAndSlug(sourceId, skillPath)
                .map(RegistrySkill::upstreamNamespace).orElse(null);
        String baseUrl = sources.findById(sourceId).map(RegistrySource::baseUrl).orElse(null);
        if (namespace == null || namespace.isBlank() || baseUrl == null || baseUrl.isBlank()) {
            return RegistryProvenanceResolution.unresolved();
        }
        return RegistryProvenanceResolution.resolved(new RegistryPackageProvenance(
                namespace, skillPath, sourceVersion,
                RegistryPackageProvenance.downloadUrl(baseUrl, namespace, skillPath)));
    }

    /**
     * Provenance resolution outcome for one package report. {@code NOT_REGISTRY}: GitHub tasks
     * proceed without registry coordinates. {@code RESOLVED}: the full coordinate set is stored
     * on the ingestion. {@code UNRESOLVED}: the report must be rejected so the worker defers
     * that skill.
     */
    public record RegistryProvenanceResolution(Kind kind, RegistryPackageProvenance coordinates) {
        public enum Kind { NOT_REGISTRY, RESOLVED, UNRESOLVED }

        public static RegistryProvenanceResolution notRegistry() {
            return new RegistryProvenanceResolution(Kind.NOT_REGISTRY, null);
        }

        public static RegistryProvenanceResolution unresolved() {
            return new RegistryProvenanceResolution(Kind.UNRESOLVED, null);
        }

        public static RegistryProvenanceResolution resolved(RegistryPackageProvenance coordinates) {
            return new RegistryProvenanceResolution(Kind.RESOLVED, coordinates);
        }
    }
}
