package com.quant.finance.execution.dto.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/** Body of PUT /end-of-day-close: switch it on or off, and how many minutes before the regular close to close. */
public record EndOfDayCloseRequest(
    @NotNull Boolean enabled,
    @NotNull @Min(1) @Max(60) Integer minutesBeforeClose) {
}
