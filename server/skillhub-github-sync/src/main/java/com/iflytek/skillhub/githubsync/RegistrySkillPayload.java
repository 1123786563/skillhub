package com.iflytek.skillhub.githubsync;

import java.util.List;

/** Wire shape of one upstream catalog entry posted to the registry-skill-check endpoint. */
public record RegistrySkillPayload(
        String namespace,
        String slug,
        String name,
        String description,
        String descriptionZh,
        String version,
        String category,
        List<String> tags,
        String raw) {

    public RegistrySkillPayload {
        tags = tags == null ? List.of() : List.copyOf(tags);
    }
}
