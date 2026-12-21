package com.quant.finance.execution.dto.api;

import com.ib.client.OrderType;
import com.quant.finance.execution.enums.PositionType;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.StrategyType;
import com.quant.finance.execution.enums.TakeProfitMode;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * Create/update body for a strategy. buyLimitCeiling multiplies the close for a BUY limit price (e.g. 1.005);
 * sellLimitFloor multiplies the open for a SELL limit price (e.g. 0.995). Percentages take two decimals (1.5 = 1.5%).
 *
 * <p>Protective orders: stopMode FIXED (default), TRAILING or FIXED_THEN_TRAIL; takeProfitMode FIXED (default), NONE
 * or TRAIL_AFTER_TARGET. trailingStopPercentage is the trail (empty: stopLossPercentage is used),
 * trailActivationPercentage is FIXED_THEN_TRAIL's profit before trailing starts, lockInTrailingPercentage is
 * TRAIL_AFTER_TARGET's tight trail. Which combinations are allowed is checked by the service
 * ({@code ProtectiveOrders.problem}).
 */
public record StrategyRequest(
    @NotBlank @Size(max = 200) String name,
    @NotNull StrategyType type,
    @NotNull PositionType positionType,
    @NotNull OrderType buyOrderType,
    @NotNull @DecimalMin("0.5") @DecimalMax("9.999") BigDecimal buyLimitCeiling,
    @NotNull OrderType sellOrderType,
    @NotNull @DecimalMin("0.1") @DecimalMax("99.999") BigDecimal sellLimitFloor,
    @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal maxPositionAmount,
    @NotNull @DecimalMin("0.01") @DecimalMax("1000") @Digits(integer = 4, fraction = 2) BigDecimal takeProfitPercentage,
    @NotNull @DecimalMin("0.01") @DecimalMax("99.99") @Digits(integer = 4, fraction = 2) BigDecimal stopLossPercentage,
    @Size(max = 500) String description,
    StopMode stopMode,
    @DecimalMin("0.01") @DecimalMax("50") @Digits(integer = 4, fraction = 2) BigDecimal trailingStopPercentage,
    @DecimalMin("0.01") @DecimalMax("1000") @Digits(integer = 4, fraction = 2) BigDecimal trailActivationPercentage,
    TakeProfitMode takeProfitMode,
    @DecimalMin("0.01") @DecimalMax("50") @Digits(integer = 4, fraction = 2) BigDecimal lockInTrailingPercentage) {
}
