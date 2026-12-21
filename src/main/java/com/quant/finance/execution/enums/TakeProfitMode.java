package com.quant.finance.execution.enums;

/** How an entry takes profit (strategy.take_profit_mode). */
public enum TakeProfitMode {
  /** A LMT order at the target, today's behaviour. */
  FIXED,
  /** No take-profit order: the stop (usually trailing) or a strategy signal exits. */
  NONE,
  /**
   * No LMT order: when the price reaches the target, IB turns the fixed stop into a tight trailing stop (the lock-in
   * percent), so the profit is protected and the trade can still run. Only with a FIXED stop.
   */
  TRAIL_AFTER_TARGET
}
