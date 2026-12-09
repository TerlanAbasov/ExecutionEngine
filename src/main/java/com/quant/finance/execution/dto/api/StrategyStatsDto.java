package com.quant.finance.execution.dto.api;

import java.math.BigDecimal;

/** Lifetime numbers for one strategy, from its orders and fills. */
public record StrategyStatsDto(Integer strategyId, String name, long entryOrders, long filledEntries, long fills,
                               BigDecimal realizedPnl, BigDecimal commission) {
}
