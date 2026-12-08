package com.iflytek.skillhub.service;

import com.iflytek.skillhub.domain.audit.AuditLog;
import com.iflytek.skillhub.domain.audit.AuditLogRepository;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.dto.RegistrySourceResponse;
import com.iflytek.skillhub.githubsync.RegistrySource;
import com.iflytek.skillhub.githubsync.RegistrySourceRepository;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import com.iflytek.skillhub.repository.RegistrySyncAdminQueryRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistrySourceAdminAppServiceTest {
    private final FakeSourceRepository sources = new FakeSourceRepository();
    private final FakeAuditLogRepository audits = new FakeAuditLogRepository();
    private final RegistrySourceAdminAppService service = new RegistrySourceAdminAppService(
            sources, new RegistrySyncAdminQueryRepository(null),
            new AuditLogService(audits, Clock.systemUTC()), new RequestIdAccessor());

    @Test
    void updateStatusWritesStatusAndAuditsTheChange() {
        sources.add(new RegistrySource(1, "https://api.skillhub.cn", "PAUSED", 1440, 50, 257566,
                Instant.EPOCH, Instant.EPOCH));

        RegistrySourceResponse response = service.updateStatus(1, "ENABLED", "admin",
                new AuditRequestContext("127.0.0.1", "agent"));

        assertThat(response.status()).isEqualTo("ENABLED");
        assertThat(response.lastTotal()).isEqualTo(257566);
        assertThat(sources.all.get(0).status()).isEqualTo("ENABLED");
        assertThat(sources.statusUpdates).containsExactly(new StatusUpdate(1, "ENABLED"));
        assertThat(audits.saved).hasSize(1);
        assertThat(audits.saved.get(0).getAction()).isEqualTo("UPDATE_REGISTRY_SOURCE_STATUS");
        assertThat(audits.saved.get(0).getTargetType()).isEqualTo("REGISTRY_SOURCE");
        assertThat(audits.saved.get(0).getTargetId()).isEqualTo(1L);
        assertThat(audits.saved.get(0).getDetailJson())
                .contains("\"previousStatus\":\"PAUSED\"", "\"status\":\"ENABLED\"");
    }

    @Test
    void updateStatusOnlyAcceptsEnabledOrPaused() {
        assertThatThrownBy(() -> service.updateStatus(1, "RUNNING", "admin",
                new AuditRequestContext("127.0.0.1", "agent")))
                .isInstanceOf(DomainBadRequestException.class);
        assertThat(sources.statusUpdates).isEmpty();
    }

    @Test
    void updateStatusRejectsUnknownSource() {
        assertThatThrownBy(() -> service.updateStatus(99, "PAUSED", "admin",
                new AuditRequestContext("127.0.0.1", "agent")))
                .isInstanceOf(DomainNotFoundException.class);
    }

    private record StatusUpdate(long sourceId, String status) {}

    private static final class FakeSourceRepository implements RegistrySourceRepository {
        private final List<RegistrySource> all = new ArrayList<>();
        private final List<StatusUpdate> statusUpdates = new ArrayList<>();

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
            statusUpdates.add(new StatusUpdate(sourceId, status));
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).id() == sourceId) {
                    RegistrySource previous = all.get(i);
                    all.set(i, new RegistrySource(previous.id(), previous.baseUrl(), status,
                            previous.scanIntervalMinutes(), previous.batchPages(), previous.lastTotal(),
                            previous.createdAt(), previous.updatedAt()));
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean recordLastTotal(long sourceId, int lastTotal) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FakeAuditLogRepository implements AuditLogRepository {
        private final List<AuditLog> saved = new ArrayList<>();

        @Override
        public AuditLog save(AuditLog auditLog) {
            saved.add(auditLog);
            return auditLog;
        }

        @Override
        public org.springframework.data.domain.Page<AuditLog> search(
                String actorUserId, String action, org.springframework.data.domain.Pageable pageable) {
            throw new UnsupportedOperationException();
        }
    }
}
