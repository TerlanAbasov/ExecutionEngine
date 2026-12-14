package com.quant.finance.execution.dto.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/** The symbols to stream at one timeframe; it replaces the previous list (empty stops them all). */
public record MarketSubscriptionRequest(@NotNull @Size(max = 500) List<@NotBlank @Size(max = 15) String> symbols) {
}
