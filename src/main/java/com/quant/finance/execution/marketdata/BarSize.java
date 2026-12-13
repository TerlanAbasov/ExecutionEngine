package com.quant.finance.execution.marketdata;

import java.util.Locale;

/** Bar intervals served to DecisionEngine, named as DecisionEngine (and Alpaca) name them. */
public enum BarSize {
  MIN1("1Min", "1 min"),
  DAY1("1Day", "1 day");

  /** The name DecisionEngine uses: 1Min, 1Day. */
  public final String label;
  /** The barSizeSetting IB expects. */
  public final String ibSetting;

  BarSize(String label, String ibSetting) {
    this.label = label;
    this.ibSetting = ibSetting;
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
