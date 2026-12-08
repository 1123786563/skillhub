package com.iflytek.skillhub.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record RegistrySourceStatusRequest(
        @NotNull Long sourceId,
        @NotBlank String status) {}
