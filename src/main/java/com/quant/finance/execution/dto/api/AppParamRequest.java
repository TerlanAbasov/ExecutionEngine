package com.quant.finance.execution.dto.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of PUT /params/{key}: the new value, e.g. "15s", "true" or a chat id; checked against the key's kind. */
public record AppParamRequest(@NotBlank @Size(max = 500) String value) {
}
