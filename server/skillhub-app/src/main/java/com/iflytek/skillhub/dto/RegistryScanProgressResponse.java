package com.iflytek.skillhub.dto;

public record RegistryScanProgressResponse(
        long sourceId,
        String baseUrl,
        String status,
        int totalPages,
        int inProgress,
        int completed) {}
