package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.enums.KillSwitchAction;
import com.quant.finance.execution.enums.KillSwitchScope;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalTime;

/**
 * Create/update body for a kill switch. scopeValue is the strategy name or symbol (empty for GLOBAL). The limits are
 * optional; orderWindowMinutes (default 60) is the window for maxOrderCount and maxErrorCount.
 */
public record KillSwitchRequest(
    @NotNull KillSwitchScope scope,
    @Size(max = 200) String scopeValue,
    KillSwitchAction triggerAction,
    @DecimalMin(value = "0", inclusive = false) BigDecimal maxDailyLoss,
    @Min(1) Integer maxOrderCount,
    @Min(1) Integer maxErrorCount,
    @Min(1) Integer orderWindowMinutes,
    LocalTime scheduledStart,
    LocalTime scheduledEnd) {
}
