package com.quant.finance.execution.dto.api;

import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.ib.client.Types.TimeInForce;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * A stock order placed exactly as given (no strategy sizing, no take-profit/stop-loss bracket). side is BUY or SELL;
 * orderType is MKT, LMT, STP or STP_LMT; limitPrice is required for LMT and STP_LMT, stopPrice for STP and STP_LMT;
 * tif defaults to DAY. strategy is optional: it only labels the order, and a stopped strategy or a kill switch on it
 * refuses the order.
 */
public record ManualOrderRequest(
    @NotBlank @Size(max = 32) String symbol,
    @NotNull Action side,
    @NotNull @Positive @Max(1_000_000) Double quantity,
    @NotNull OrderType orderType,
    @DecimalMin(value = "0", inclusive = false) BigDecimal limitPrice,
    @DecimalMin(value = "0", inclusive = false) BigDecimal stopPrice,
    TimeInForce tif,
    @Size(max = 200) String strategy) {
}
