package com.iflytek.skillhub.controller.admin;

import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.dto.RegistryScanProgressResponse;
import com.iflytek.skillhub.dto.RegistrySourceResponse;
import com.iflytek.skillhub.service.AuditRequestContext;
import com.iflytek.skillhub.service.RegistrySourceAdminAppService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminRegistrySyncControllerTest {
    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private RegistrySourceAdminAppService registrySources;

    @Test
    void getSourceReturnsSourcesForSuperAdmin() throws Exception {
        when(registrySources.sources()).thenReturn(List.of(
                new RegistrySourceResponse(1, "https://api.skillhub.cn", "PAUSED", 1440, 50, 257566)));

        mockMvc.perform(get("/api/v1/admin/github-sync/registry/source")
                        .with(authentication(superAdminAuth())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].sourceId").value(1))
                .andExpect(jsonPath("$.data[0].baseUrl").value("https://api.skillhub.cn"))
                .andExpect(jsonPath("$.data[0].status").value("PAUSED"));
    }

    @Test
    void updateStatusDelegatesEnableToService() throws Exception {
        when(registrySources.updateStatus(eq(1L), eq("ENABLED"), eq("admin"), any()))
                .thenReturn(new RegistrySourceResponse(1, "https://api.skillhub.cn", "ENABLED", 1440, 50, 257566));

        mockMvc.perform(put("/api/v1/admin/github-sync/registry/source/status")
                        .with(authentication(superAdminAuth()))
                        .with(csrf())
                        .contentType("application/json")
                        .content("""
                                {"sourceId": 1, "status": "ENABLED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("ENABLED"));

        verify(registrySources).updateStatus(eq(1L), eq("ENABLED"), eq("admin"),
                any(AuditRequestContext.class));
    }

    @Test
    void getScansReturnsProgressForSuperAdmin() throws Exception {
        when(registrySources.scanProgress()).thenReturn(List.of(
                new RegistryScanProgressResponse(1, "https://api.skillhub.cn", "ENABLED", 300, 6, 52)));

        mockMvc.perform(get("/api/v1/admin/github-sync/registry/scans")
                        .with(authentication(superAdminAuth())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].inProgress").value(6))
                .andExpect(jsonPath("$.data[0].completed").value(52));
    }

    @Test
    void endpointsRejectNonSuperAdmin() throws Exception {
        mockMvc.perform(get("/api/v1/admin/github-sync/registry/source")
                        .with(authentication(skillAdminAuth())))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/v1/admin/github-sync/registry/source/status")
                        .with(authentication(skillAdminAuth()))
                        .with(csrf())
                        .contentType("application/json")
                        .content("""
                                {"sourceId": 1, "status": "PAUSED"}
                                """))
                .andExpect(status().isForbidden());
    }

    private UsernamePasswordAuthenticationToken superAdminAuth() {
        PlatformPrincipal principal = new PlatformPrincipal("admin", "admin", "a@example.com",
                "", "github", Set.of("SUPER_ADMIN"));
        return new UsernamePasswordAuthenticationToken(principal, null,
                List.of(new SimpleGrantedAuthority("ROLE_SUPER_ADMIN")));
    }

    private UsernamePasswordAuthenticationToken skillAdminAuth() {
        PlatformPrincipal principal = new PlatformPrincipal("reviewer", "reviewer", "r@example.com",
                "", "github", Set.of("SKILL_ADMIN"));
        return new UsernamePasswordAuthenticationToken(principal, null,
                List.of(new SimpleGrantedAuthority("ROLE_SKILL_ADMIN")));
    }
}
