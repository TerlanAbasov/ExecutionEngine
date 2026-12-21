package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.entity.StrategyEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/** A strategy with its protective-order settings (see StrategyRequest for what each one means). */
public record StrategyDto(Integer id, String name, String type, String positionType, String status,
                          String buyOrderType, BigDecimal buyLimitCeiling, String sellOrderType,
                          BigDecimal sellLimitFloor, BigDecimal maxPositionAmount, BigDecimal takeProfitPercentage,
                          BigDecimal stopLossPercentage, String description, LocalDateTime createdAt,
                          LocalDateTime updatedAt, String stopMode, BigDecimal trailingStopPercentage,
                          BigDecimal trailActivationPercentage, String takeProfitMode,
                          BigDecimal lockInTrailingPercentage) {

  public static StrategyDto of(StrategyEntity s) {
    return new StrategyDto(s.getId(), s.getName(), s.getType().name(), s.getPositionType().name(),
        s.getStatus().name(), s.getBuyOrderType().name(), s.getBuyLimitCeiling(), s.getSellOrderType().name(),
        s.getSellLimitFloor(), s.getMaxPositionAmount(), s.getTakeProfitPercentage(), s.getStopLossPercentage(),
        s.getDescription(), s.getCreatedAt(), s.getUpdatedAt(),
        s.getStopMode() != null ? s.getStopMode().name() : "FIXED", s.getTrailingStopPercentage(),
        s.getTrailActivationPercentage(),
        s.getTakeProfitMode() != null ? s.getTakeProfitMode().name() : "FIXED", s.getLockInTrailingPercentage());
  }
}
