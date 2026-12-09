package com.iflytek.skillhub.domain.skill.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SkillLifecycleProjectionServiceDisplayVersionTest {
    private static final String DECLARED = "{\"name\":\"skill-a\",\"upstreamVersion\":\"%s\",\"githubContentSha256\":\"abc\"}";

    @Test
    void upstreamDeclaredVersionIsShownWithoutTheVPrefix() {
        assertThat(SkillLifecycleProjectionService.displayVersion(DECLARED.formatted("1.4.0 "), 2)).isEqualTo("1.4.0");
        assertThat(SkillLifecycleProjectionService.displayVersion(DECLARED.formatted("v2.1.0"), 1)).isEqualTo("2.1.0");
        assertThat(SkillLifecycleProjectionService.displayVersion(DECLARED.formatted("V1.3.4"), 1)).isEqualTo("1.3.4");
    }

    @Test
    void undeclaredUpstreamVersionIsNumberedFromTheContentRevision() {
        assertThat(SkillLifecycleProjectionService.displayVersion(DECLARED.formatted(""), 1)).isEqualTo("0.0.1");
        assertThat(SkillLifecycleProjectionService.displayVersion(DECLARED.formatted("  "), 3)).isEqualTo("0.0.3");
        assertThat(SkillLifecycleProjectionService.displayVersion("{\"upstreamVersion\":null}", 2)).isEqualTo("0.0.2");
        assertThat(SkillLifecycleProjectionService.displayVersion("{\"upstreamVersion\":1.5}", 2)).isEqualTo("0.0.2");
        assertThat(SkillLifecycleProjectionService.displayVersion(null, 1)).isEqualTo("0.0.1");
        assertThat(SkillLifecycleProjectionService.displayVersion("not json", 4)).isEqualTo("0.0.4");
    }

    @Test
    void handUploadedVersionKeepsItsStoredVersion() {
        assertThat(SkillLifecycleProjectionService.displayVersion(DECLARED.formatted("1.0.0"), null)).isNull();
        assertThat(SkillLifecycleProjectionService.displayVersion(null, null)).isNull();
    }
}
