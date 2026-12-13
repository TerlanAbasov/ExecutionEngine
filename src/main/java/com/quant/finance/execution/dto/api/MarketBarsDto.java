package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.marketdata.MarketBar;
import java.util.List;

/** Bars for one symbol, oldest first; {@code time} is each bar's start as an ISO-8601 instant (UTC). */
public record MarketBarsDto(String symbol, String timeframe, String source, List<Bar> bars) {

  public record Bar(String time, double open, double high, double low, double close, double volume) {
    public static Bar of(MarketBar bar) {
      return new Bar(bar.time().toString(), bar.open(), bar.high(), bar.low(), bar.close(), bar.volume());
    }
  }

  public static MarketBarsDto of(String symbol, String timeframe, List<MarketBar> bars) {
    return new MarketBarsDto(symbol, timeframe, "ib", bars.stream().map(Bar::of).toList());
  }
}
