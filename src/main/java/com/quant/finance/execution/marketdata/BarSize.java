package com.quant.finance.execution.marketdata;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/** Bar intervals served to DecisionEngine, named as DecisionEngine (and Alpaca) name them. */
public enum BarSize {
  MIN1("1Min", "1 min", "1 D"),
  DAY1("1Day", "1 day", "5 D");

  /** The name DecisionEngine uses: 1Min, 1Day. */
  public final String label;
  /** The barSizeSetting IB expects. */
  public final String ibSetting;
  /**
   * History a live stream starts with. Only its newest bar is used (as the forming bar); DecisionEngine backfills
   * the rest itself. A day, not minutes, so IB has something to send on weekends and holidays too.
   */
  public final String streamDuration;

  BarSize(String label, String ibSetting, String streamDuration) {
    this.label = label;
    this.ibSetting = ibSetting;
    this.streamDuration = streamDuration;
  }

  /** When the bar that started at {@code start} ends: a minute later, or at the next New York midnight. */
  public Instant end(Instant start) {
    return this == MIN1
        ? start.plus(Duration.ofMinutes(1))
        : start.atZone(IbMarketDataService.NEW_YORK).plusDays(1).toInstant();
  }

  public static BarSize from(String value) {
    if (value != null) {
      String wanted = value.trim().toLowerCase(Locale.ROOT);
      for (BarSize size : values()) {
        if (size.label.toLowerCase(Locale.ROOT).equals(wanted)) {
          return size;
        }
      }
    }
    throw new IllegalArgumentException("timeframe must be 1Min or 1Day, not " + value);
  }
}
