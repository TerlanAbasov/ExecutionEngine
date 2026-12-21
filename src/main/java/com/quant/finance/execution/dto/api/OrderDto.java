package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.OrderEntity;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;

/**
 * An order with its fills. filledQuantity/avgFillPrice are summed from the executions. Protective orders also carry
 * how their stop behaves: stopMode/takeProfitMode, a TRAIL's trailingPercent, an adjustable stop's triggerPrice,
 * adjustedStopPrice and adjustedTrailingPercent, and reportedStopPrice (a trailing stop's price as IB last reported it).
 */
public record OrderDto(Integer id, Integer brokerOrderId, Integer parentOrderId, Integer strategyId,
                       String strategyName, Long alertId, String symbol, Integer contractId, String action,
                       String status, String orderType, Double quantity, BigDecimal limitPrice,
                       BigDecimal takeProfitPrice, BigDecimal stopLossPrice, Double filledQuantity,
                       BigDecimal avgFillPrice, LocalDateTime submittedAt, LocalDateTime filledAt,
                       LocalDateTime createdAt, LocalDateTime updatedAt, String errorMessage, String traceId,
                       String createdBy, List<ExecutionDto> executions, String stopMode, String takeProfitMode,
                       BigDecimal trailingPercent, BigDecimal triggerPrice, BigDecimal adjustedStopPrice,
                       BigDecimal adjustedTrailingPercent, BigDecimal reportedStopPrice) {

  public static OrderDto of(OrderEntity o) {
    List<ExecutionEntity> fills = o.getExecutions();
    double filled = 0;
    BigDecimal notional = BigDecimal.ZERO;
    for (ExecutionEntity e : fills) {
      double qty = e.getFilledQuantity() != null ? e.getFilledQuantity() : 0;
      filled += qty;
      if (e.getPrice() != null) {
        notional = notional.add(e.getPrice().multiply(BigDecimal.valueOf(qty)));
      }
    }
    BigDecimal avg = filled > 0 ? notional.divide(BigDecimal.valueOf(filled), 4, RoundingMode.HALF_UP) : null;
    return new OrderDto(o.getId(), o.getBrokerOrderId(), o.getParentOrderId(),
        o.getStrategy() != null ? o.getStrategy().getId() : null,
        o.getStrategy() != null ? o.getStrategy().getName() : null,
        o.getAlert() != null ? o.getAlert().getId() : null,
        o.getSymbol(), o.getContractId(),
        o.getAction() != null ? o.getAction().name() : null,
        o.getStatus() != null ? o.getStatus().name() : null,
        o.getOrderType() != null ? o.getOrderType().name() : null,
        o.getQuantity(), o.getLimitPrice(), o.getTakeProfitPrice(), o.getStopLossPrice(), filled, avg,
        o.getSubmittedAt(), o.getFilledAt(), o.getCreatedAt(), o.getUpdatedAt(), o.getErrorMessage(),
        o.getTraceId(), o.getCreatedBy(), fills.stream().map(ExecutionDto::of).toList(),
        o.getStopMode() != null ? o.getStopMode().name() : null,
        o.getTakeProfitMode() != null ? o.getTakeProfitMode().name() : null,
        o.getTrailingPercent(), o.getTriggerPrice(), o.getAdjustedStopPrice(), o.getAdjustedTrailingPercent(),
        o.getReportedStopPrice());
  }
}
