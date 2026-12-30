package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.MarketBarsDto;
import com.quant.finance.execution.dto.api.MarketHoursDto;
import com.quant.finance.execution.dto.api.MarketPricesDto;
import com.quant.finance.execution.dto.api.MarketSubscriptionRequest;
import com.quant.finance.execution.dto.api.MarketSubscriptionsDto;
import com.quant.finance.execution.marketdata.BarSize;
import com.quant.finance.execution.marketdata.IbMarketDataService;
import com.quant.finance.execution.marketdata.LiveBarFeed;
import com.quant.finance.execution.marketdata.MarketHoursService;
import com.quant.finance.execution.marketdata.TradingHours;
import com.quant.finance.execution.security.Roles;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * IB market data for DecisionEngine (and EngineUI). Errors answer {"message"}: 400 bad parameters, 404 unknown
 * symbol, 409 too many streams, 424 no market data subscription, 429 IB pacing, 503 gateway not connected, 504 IB
 * too slow. Reads are open to SERVICE, USER and ADMIN; changing the subscriptions needs SERVICE or ADMIN
 * (SecurityConfig).
 */
@RestController
@RequestMapping("/api/v1/market-data")
@RequiredArgsConstructor
public class MarketDataController {

  private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9.\\-]{1,15}");
  private static final int MAX_PRICE_SYMBOLS = 200;

  private final IbMarketDataService marketData;
  private final LiveBarFeed feed;
  private final MarketHoursService marketHours;

  /** Historical bars with from <= time < to (ISO-8601 instants). */
  @GetMapping("/bars")
  public MarketBarsDto bars(@RequestParam String symbol, @RequestParam String timeframe,
                            @RequestParam Instant from, @RequestParam Instant to) {
    String normalized = symbol(symbol);
    BarSize size = BarSize.from(timeframe);
    return MarketBarsDto.of(normalized, size.label, marketData.historicalBars(normalized, size, from, to));
  }

  /**
   * The symbol's regular and extended sessions from IB (holidays and half-days included), and whether each is open
   * now. DecisionEngine uses it to trade only in the session it is set to. Kept for a few hours after asking IB.
   */
  @GetMapping("/hours")
  public MarketHoursDto hours(@RequestParam String symbol) {
    String normalized = symbol(symbol);
    TradingHours hours = marketHours.hours(normalized, java.time.Duration.ofSeconds(15));
    return MarketHoursDto.of(normalized, hours, marketHours.now());
  }

  /** The live bar streams asked for, and the state of each. */
  @GetMapping("/subscriptions")
  public MarketSubscriptionsDto subscriptions() {
    return feed.subscriptions();
  }

  /**
   * Replaces the symbols streamed at {@code timeframe} (1Min or 1Day); streams open and close within seconds. 409
   * when all timeframes together would need more streams than allowed. The subscriptions lapse when no client has
   * been on {@code /stream} for a few minutes, so DecisionEngine sends them again whenever it connects.
   */
  @PutMapping("/subscriptions/{timeframe}")
  public MarketSubscriptionsDto replaceSubscriptions(@PathVariable String timeframe,
                                                     @Valid @RequestBody MarketSubscriptionRequest request) {
    BarSize size = BarSize.from(timeframe);
    List<String> symbols = request.symbols().stream().map(MarketDataController::symbol).distinct().toList();
    return feed.replaceSubscriptions(size, symbols, Roles.currentUsername());
  }

  /**
   * Cancels one subscribed stream and opens it again at once (a manual repair). 404 when the symbol is not
   * subscribed at that timeframe. SERVICE or ADMIN (SecurityConfig).
   */
  @PostMapping("/subscriptions/{timeframe}/{symbol}/restart")
  public Map<String, String> restart(@PathVariable String timeframe, @PathVariable String symbol) {
    BarSize size = BarSize.from(timeframe);
    return Map.of("message", feed.restart(symbol(symbol), size, Roles.currentUsername()));
  }

  /**
   * Server-sent events with the closed bars of the subscribed streams: bar, revised, subscribed, stale and reset
   * (see LiveBarFeed). After a reconnect, send the last event's id as Last-Event-ID to get what was missed.
   */
  @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter stream(@RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
    return feed.connect(lastEventId);
  }

  /** Latest prices, symbols comma-separated: a live stream's last price when fresh, else an IB snapshot. */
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
    return new MarketPricesDto("ib", feed.latestPrices(list));
  }

  static String symbol(String raw) {
    String symbol = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    if (!SYMBOL.matcher(symbol).matches()) {
      throw new IllegalArgumentException("Invalid symbol: " + raw);
    }
    return symbol;
  }
}
