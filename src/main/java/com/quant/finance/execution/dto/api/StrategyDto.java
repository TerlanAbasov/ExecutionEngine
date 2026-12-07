package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.entity.StrategyEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;

public record StrategyDto(Integer id, String name, String type, String positionType, String status,
                          String buyOrderType, BigDecimal buyLimitCeiling, String sellOrderType,
                          BigDecimal sellLimitFloor, BigDecimal maxPositionAmount, Integer takeProfitPercentage,
                          Integer stopLossPercentage, String description, LocalDateTime createdAt,
                          LocalDateTime updatedAt) {

  public static StrategyDto of(StrategyEntity s) {
    return new StrategyDto(s.getId(), s.getName(), s.getType().name(), s.getPositionType().name(),
        s.getStatus().name(), s.getBuyOrderType().name(), s.getBuyLimitCeiling(), s.getSellOrderType().name(),
        s.getSellLimitFloor(), s.getMaxPositionAmount(), s.getTakeProfitPercentage(), s.getStopLossPercentage(),
        s.getDescription(), s.getCreatedAt(), s.getUpdatedAt());
  }
}
