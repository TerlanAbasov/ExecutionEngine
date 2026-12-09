package com.quant.finance.execution.dto.api;

import com.ib.client.OrderType;
import com.quant.finance.execution.enums.PositionType;
import com.quant.finance.execution.enums.StrategyType;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * Create/update body for a strategy. buyLimitCeiling multiplies the close for a BUY limit price (e.g. 1.005);
 * sellLimitFloor multiplies the open for a SELL limit price (e.g. 0.995).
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
    @NotNull @Min(1) @Max(1000) Integer takeProfitPercentage,
    @NotNull @Min(1) @Max(100) Integer stopLossPercentage,
    @Size(max = 500) String description) {
}
