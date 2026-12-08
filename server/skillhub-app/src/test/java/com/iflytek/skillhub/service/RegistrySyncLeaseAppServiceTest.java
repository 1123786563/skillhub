package com.iflytek.skillhub.service;

import com.iflytek.skillhub.githubsync.RegistryPackageProvenance;
import com.iflytek.skillhub.githubsync.RegistrySkill;
import com.iflytek.skillhub.githubsync.RegistrySkillRepository;
import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.githubsync.RegistrySourceRepository;
import com.iflytek.skillhub.githubsync.RegistrySyncLeaseService;
import com.iflytek.skillhub.githubsync.RegistrySyncTaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RegistrySyncLeaseAppServiceTest {
    @Mock private RegistrySyncLeaseService leases;
    @Mock private RegistrySyncTaskRepository tasks;
    @Mock private RegistrySourceRepository sources;
    @Mock private RegistrySkillRepository skills;

    private RegistrySyncLeaseAppService service() {
        return new RegistrySyncLeaseAppService(leases, tasks, sources, skills);
    }

    private static RegistrySkill baseline(String namespace) {
        return new RegistrySkill(1L, 7L, namespace, "skills/demo", "d".repeat(64),
                Instant.now(), Instant.now());
    }

    @Test
    void gitHubTaskResolvesNoRegistryProvenance() {
        when(tasks.findSourceIdByTask(UUID.fromString("10000000-0000-0000-0000-000000000001")))
                .thenReturn(Optional.empty());

        var resolution = service().provenanceFor(
                UUID.fromString("10000000-0000-0000-0000-000000000001"), "skills/demo", "1.0.0");

        assertThat(resolution.kind()).isEqualTo(
                RegistrySyncLeaseAppService.RegistryProvenanceResolution.Kind.NOT_REGISTRY);
        assertThat(resolution.coordinates()).isNull();
    }

    @Test
    void unresolvableBaselineYieldsNoProvenance() {
        UUID taskId = UUID.fromString("10000000-0000-0000-0000-000000000002");
        when(tasks.findSourceIdByTask(taskId)).thenReturn(Optional.of(7L));
        when(sources.findById(7L)).thenReturn(Optional.of(new RegistrySource(
                7L, "https://api.skillhub.cn", "ENABLED", 1440, 50, 0, Instant.now(), Instant.now())));
        when(skills.findNewestBySourceAndSlug(7L, "skills/demo")).thenReturn(Optional.empty());

        var resolution = service().provenanceFor(taskId, "skills/demo", "1.0.0");

        assertThat(resolution.kind()).isEqualTo(
                RegistrySyncLeaseAppService.RegistryProvenanceResolution.Kind.UNRESOLVED);
        assertThat(resolution.coordinates()).isNull();
    }

    @Test
    void missingSourceRowYieldsNoProvenance() {
        UUID taskId = UUID.fromString("10000000-0000-0000-0000-000000000003");
        when(tasks.findSourceIdByTask(taskId)).thenReturn(Optional.of(8L));
        when(sources.findById(8L)).thenReturn(Optional.empty());
        when(skills.findNewestBySourceAndSlug(8L, "skills/demo"))
                .thenReturn(Optional.of(baseline("anthropic")));

        var resolution = service().provenanceFor(taskId, "skills/demo", "1.0.0");

        assertThat(resolution.kind()).isEqualTo(
                RegistrySyncLeaseAppService.RegistryProvenanceResolution.Kind.UNRESOLVED);
        assertThat(resolution.coordinates()).isNull();
    }

    @Test
    void fullCoordinateSetDerivesTheDownloadUrl() {
        UUID taskId = UUID.fromString("10000000-0000-0000-0000-000000000004");
        when(tasks.findSourceIdByTask(taskId)).thenReturn(Optional.of(9L));
        when(sources.findById(9L)).thenReturn(Optional.of(new RegistrySource(
                9L, "https://api.skillhub.cn", "ENABLED", 1440, 50, 0, Instant.now(), Instant.now())));
        when(skills.findNewestBySourceAndSlug(9L, "skills/demo"))
                .thenReturn(Optional.of(baseline("anthropic")));

        var resolution = service().provenanceFor(taskId, "skills/demo", "1.4.0");

        assertThat(resolution.kind()).isEqualTo(
                RegistrySyncLeaseAppService.RegistryProvenanceResolution.Kind.RESOLVED);
        RegistryPackageProvenance coordinates = resolution.coordinates();
        assertThat(coordinates.registryNamespace()).isEqualTo("anthropic");
        assertThat(coordinates.registrySlug()).isEqualTo("skills/demo");
        assertThat(coordinates.registryVersion()).isEqualTo("1.4.0");
        assertThat(coordinates.upstreamDownloadUrl()).isEqualTo(
                "https://api.skillhub.cn/api/v1/download?slug=skills%2Fdemo&namespace=anthropic");
    }
}
