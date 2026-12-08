package com.iflytek.skillhub.githubsync;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Audit coordinates stored on a package ingestion delivered by a REGISTRY_SYNC task. The download
 * endpoint is derived from the source configuration; worker-supplied URLs are never trusted.
 */
public record RegistryPackageProvenance(
        String registryNamespace,
        String registrySlug,
        String registryVersion,
        String upstreamDownloadUrl) {

    public static String downloadUrl(String baseUrl, String namespace, String slug) {
        return baseUrl + "/api/v1/download?slug=" + URLEncoder.encode(slug, StandardCharsets.UTF_8)
                + "&namespace=" + URLEncoder.encode(namespace, StandardCharsets.UTF_8);
    }
}
