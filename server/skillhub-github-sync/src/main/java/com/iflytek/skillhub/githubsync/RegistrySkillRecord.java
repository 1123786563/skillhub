package com.iflytek.skillhub.githubsync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Observed upstream skill metadata offered to the baseline. {@link #stableDigest()} hashes only the
 * stable identity/description fields; churn metrics and the raw JSON are stored but never trigger a
 * change, so a re-scan of unchanged upstream content does not re-download packages.
 */
public record RegistrySkillRecord(
        long sourceId,
        String upstreamNamespace,
        String slug,
        String name,
        String description,
        String descriptionZh,
        String version,
        String category,
        List<String> tags,
        String rawJson) {

    private static final ObjectMapper CANONICAL_JSON = new ObjectMapper();

    public RegistrySkillRecord {
        Objects.requireNonNull(upstreamNamespace, "upstreamNamespace");
        Objects.requireNonNull(slug, "slug");
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    /** SHA-256 hex over a canonical JSON of the stable fields; identical inputs always match. */
    public String stableDigest() {
        ObjectNode canonical = CANONICAL_JSON.createObjectNode();
        canonical.put("category", category);
        canonical.put("description", description);
        canonical.put("descriptionZh", descriptionZh);
        canonical.put("name", name);
        var canonicalTags = canonical.putArray("tags");
        tags.stream().filter(Objects::nonNull).distinct().sorted().forEach(canonicalTags::add);
        canonical.put("version", version);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
        return HexFormat.of().formatHex(
                digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    }
}
