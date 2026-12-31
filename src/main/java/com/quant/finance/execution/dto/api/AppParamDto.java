package com.quant.finance.execution.dto.api;

import java.time.LocalDateTime;

/**
 * A parameter: value is what the engine uses now; defaultValue what it uses without a row in app_param (the old
 * application property when set, else the built-in one); overridden: a row sets it. min/max bound a duration.
 */
public record AppParamDto(String scope, String key, String value, String defaultValue, boolean overridden,
                          String kind, String min, String max, String description, String updatedBy,
                          LocalDateTime updatedAt) {
}
