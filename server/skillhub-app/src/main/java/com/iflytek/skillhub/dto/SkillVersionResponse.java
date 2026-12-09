package com.iflytek.skillhub.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

public record SkillVersionResponse(
        Long id,
        String version,
        Integer syncRevision,
        String status,
        @Schema(nullable = true) String changelog,
        int fileCount,
        long totalSize,
        @Schema(nullable = true) Instant publishedAt,
        boolean downloadAvailable,
        ComplianceSnapshotResponse complianceSnapshot,
        /** Upstream-declared version of a synced version; absent when {@code version} is the label to show. */
        @JsonInclude(JsonInclude.Include.NON_NULL) String displayVersion
) {}
