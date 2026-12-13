package com.quant.finance.execution.marketdata;

import java.time.Instant;

/** One OHLCV bar; {@code time} is the bar's start. */
public record MarketBar(Instant time, double open, double high, double low, double close, double volume) {
}
