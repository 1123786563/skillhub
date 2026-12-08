package com.iflytek.skillhub.service;

import com.iflytek.skillhub.domain.audit.AuditDetail;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.dto.RegistryScanProgressResponse;
import com.iflytek.skillhub.dto.RegistrySourceResponse;
import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.githubsync.RegistrySourceRepository;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import com.iflytek.skillhub.repository.RegistrySyncAdminQueryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/** Admin enable/pause of registry upstream sources, with the required audit trail. */
@Service
public class RegistrySourceAdminAppService {
    private static final Set<String> STATUSES = Set.of("ENABLED", "PAUSED");

    private final RegistrySourceRepository sources;
    private final RegistrySyncAdminQueryRepository scans;
    private final AuditLogService audits;
    private final RequestIdAccessor requestIds;

    public RegistrySourceAdminAppService(RegistrySourceRepository sources,
                                         RegistrySyncAdminQueryRepository scans,
                                         AuditLogService audits, RequestIdAccessor requestIds) {
        this.sources = sources;
        this.scans = scans;
        this.audits = audits;
        this.requestIds = requestIds;
    }

    public List<RegistrySourceResponse> sources() {
        return sources.findAll().stream()
                .map(source -> new RegistrySourceResponse(source.id(), source.baseUrl(),
                        source.status(), source.scanIntervalMinutes(), source.batchPages(),
                        source.lastTotal()))
                .toList();
    }

    public List<RegistryScanProgressResponse> scanProgress() {
        return scans.scanProgress();
    }

    @Transactional
    public RegistrySourceResponse updateStatus(long sourceId, String status,
            String actorId, AuditRequestContext context) {
        if (!STATUSES.contains(status)) {
            throw new DomainBadRequestException("error.githubSync.registrySource.status");
        }
        RegistrySource previous = sources.findById(sourceId)
                .orElseThrow(() -> new DomainNotFoundException("error.githubSync.registrySource.notFound"));
        if (!sources.updateStatus(sourceId, status)) {
            throw new DomainNotFoundException("error.githubSync.registrySource.notFound");
        }
        audits.record(actorId, "UPDATE_REGISTRY_SOURCE_STATUS", "REGISTRY_SOURCE", sourceId,
                requestIds.current(), context.clientIp(), context.userAgent(),
                AuditDetail.builder()
                        .put("baseUrl", previous.baseUrl())
                        .put("previousStatus", previous.status())
                        .put("status", status).build());
        return new RegistrySourceResponse(sourceId, previous.baseUrl(), status,
                previous.scanIntervalMinutes(), previous.batchPages(), previous.lastTotal());
    }
}
