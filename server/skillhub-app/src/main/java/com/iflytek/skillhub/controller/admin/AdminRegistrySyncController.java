package com.iflytek.skillhub.controller.admin;

import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.controller.BaseApiController;
import com.iflytek.skillhub.dto.ApiResponse;
import com.iflytek.skillhub.dto.RegistryScanProgressResponse;
import com.iflytek.skillhub.dto.RegistrySourceResponse;
import com.iflytek.skillhub.dto.RegistrySourceStatusRequest;
import com.iflytek.skillhub.service.AuditRequestContext;
import com.iflytek.skillhub.service.RegistrySourceAdminAppService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/github-sync/registry")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@Tag(name = "GitHub Sync Admin")
public class AdminRegistrySyncController extends BaseApiController {
    private final RegistrySourceAdminAppService registrySources;

    public AdminRegistrySyncController(com.iflytek.skillhub.dto.ApiResponseFactory responseFactory,
                                       RegistrySourceAdminAppService registrySources) {
        super(responseFactory);
        this.registrySources = registrySources;
    }

    @GetMapping("/source")
    @Operation(summary = "查看注册表上游来源配置与启停状态")
    public ApiResponse<List<RegistrySourceResponse>> sources() {
        return ok("response.success.read", registrySources.sources());
    }

    @PutMapping("/source/status")
    @Operation(summary = "启用或暂停注册表上游来源")
    public ApiResponse<RegistrySourceResponse> updateStatus(@Valid @RequestBody RegistrySourceStatusRequest body,
            @AuthenticationPrincipal PlatformPrincipal principal, HttpServletRequest request) {
        return ok("response.success.updated", registrySources.updateStatus(body.sourceId(),
                body.status(), principal.userId(), AuditRequestContext.from(request)));
    }

    @GetMapping("/scans")
    @Operation(summary = "查看注册表目录扫描进度")
    public ApiResponse<List<RegistryScanProgressResponse>> scans() {
        return ok("response.success.read", registrySources.scanProgress());
    }
}
