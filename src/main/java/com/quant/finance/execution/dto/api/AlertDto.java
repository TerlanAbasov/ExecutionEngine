package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.entity.AlertEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;

public record AlertDto(Long id, String symbol, String action, String strategy, String assetClass, String exchange,
                       Integer interval, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
                       LocalDateTime barTime, LocalDateTime generatedTime, LocalDateTime createdAt,
                       LocalDateTime updatedAt, String state, String description, String json) {

  public static AlertDto of(AlertEntity a) {
    return new AlertDto(a.getId(), a.getSymbol(), a.getAction() != null ? a.getAction().name() : null,
        a.getStrategy(), a.getAssetClass(), a.getExchange(), a.getInterval(), a.getOpen(), a.getHigh(),
        a.getLow(), a.getClose(), a.getBarTime(), a.getGeneratedTime(), a.getCreatedAt(), a.getUpdatedAt(),
        a.getState() != null ? a.getState().name() : null, a.getDescription(), a.getJson());
  }
}
