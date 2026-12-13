package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.MarketBarsDto;
import com.quant.finance.execution.dto.api.MarketPricesDto;
import com.quant.finance.execution.marketdata.BarSize;
import com.quant.finance.execution.marketdata.IbMarketDataService;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * IB market data for DecisionEngine (and EngineUI). Errors answer {"message"}: 400 bad parameters, 404 unknown
 * symbol, 424 no market data subscription, 429 IB pacing, 503 gateway not connected, 504 IB too slow.
 */
@RestController
@RequestMapping("/api/v1/market-data")
@RequiredArgsConstructor
public class MarketDataController {

  private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9.\\-]{1,15}");
  private static final int MAX_PRICE_SYMBOLS = 200;

  private final IbMarketDataService marketData;

  /** Historical bars with from <= time < to (ISO-8601 instants). */
  @GetMapping("/bars")
  public MarketBarsDto bars(@RequestParam String symbol, @RequestParam String timeframe,
                            @RequestParam Instant from, @RequestParam Instant to) {
    String normalized = symbol(symbol);
    BarSize size = BarSize.from(timeframe);
    return MarketBarsDto.of(normalized, size.label, marketData.historicalBars(normalized, size, from, to));
  }

  /** Live bars over the last lookbackDays from a streaming subscription; the newest may still be forming. */
  @GetMapping("/live-bars")
  public MarketBarsDto liveBars(@RequestParam String symbol, @RequestParam String timeframe,
                                @RequestParam int lookbackDays) {
    String normalized = symbol(symbol);
    BarSize size = BarSize.from(timeframe);
    return MarketBarsDto.of(normalized, size.label, marketData.liveBars(normalized, size, lookbackDays));
  }

  /** Latest prices, symbols comma-separated. */
  @GetMapping("/prices")
  public MarketPricesDto prices(@RequestParam String symbols) {
    List<String> list = Arrays.stream(symbols.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .map(MarketDataController::symbol)
        .distinct()
        .toList();
    if (list.size() > MAX_PRICE_SYMBOLS) {
      throw new IllegalArgumentException("At most " + MAX_PRICE_SYMBOLS + " symbols per call");
    }
    return new MarketPricesDto("ib", marketData.latestPrices(list));
  }

  static String symbol(String raw) {
    String symbol = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    if (!SYMBOL.matcher(symbol).matches()) {
      throw new IllegalArgumentException("Invalid symbol: " + raw);
    }
    return symbol;
  }
}
