package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.model.Position;

/** An open position with the PnL figures from IB's latest per-position PnL answer. */
public record PositionDto(String symbol, Integer contractId, String securityType, String currency, Double quantity,
                          Double averageCost, Double dailyPnL, Double unrealizedPnl, Double realizedPnl,
                          Double marketValue) {

  public static PositionDto of(Position p) {
    return new PositionDto(p.getSymbol(), p.getContractId(), p.getSecurityType(), p.getCurrency(), p.getQuantity(),
        p.getAverageCost(), p.getDailyPnL(), p.getUnrealizedPnl(), p.getRealizedPnl(), p.getValue());
  }
}
