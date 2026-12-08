package com.iflytek.skillhub.dto;

public record RegistrySourceResponse(
        long sourceId,
        String baseUrl,
        String status,
        int scanIntervalMinutes,
        int batchPages,
        int lastTotal) {}
