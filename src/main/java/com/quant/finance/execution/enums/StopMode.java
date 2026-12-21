package com.quant.finance.execution.enums;

/** How an entry's protective stop behaves (strategy.stop_mode). */
public enum StopMode {
  /** A STP at a fixed price, today's behaviour. */
  FIXED,
  /** An IB TRAIL order from the start: the stop follows the best price at the trail percent and never moves back. */
  TRAILING,
  /** A fixed STP until the price reaches the activation level, then IB turns it into a trailing stop. */
  FIXED_THEN_TRAIL
}
