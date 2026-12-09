package com.iflytek.skillhub.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

public record SkillLifecycleVersionResponse(
        Long id,
        String version,
        String status,
        String displayName,
        String summary,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer syncRevision,
        /** Upstream-declared version of a synced version; absent when {@code version} is the label to show. */
        @JsonInclude(JsonInclude.Include.NON_NULL) String displayVersion
) {
    public SkillLifecycleVersionResponse(Long id, String version, String status) {
        this(id, version, status, null, null, null, null);
    }
}
