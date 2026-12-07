package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.OrderEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;

public record ExecutionDto(Long id, String execId, Integer brokerOrderId, String symbol, String action,
                           String strategyName, BigDecimal price, Double filledQuantity, BigDecimal commission,
                           BigDecimal totalAmount, BigDecimal realizedPnl, String currency,
                           LocalDateTime createdAt) {

  public static ExecutionDto of(ExecutionEntity e) {
    OrderEntity o = e.getOrder();
    return new ExecutionDto(e.getId(), e.getExecId(), o.getBrokerOrderId(), o.getSymbol(),
        o.getAction() != null ? o.getAction().name() : null,
        o.getStrategy() != null ? o.getStrategy().getName() : null,
        e.getPrice(), e.getFilledQuantity(), e.getCommission(), e.getTotalAmount(), e.getRealizedPnl(),
        e.getCurrency(), e.getCreatedAt());
  }
}
