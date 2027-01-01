package com.quant.finance.execution.marketdata;

import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.service.ContractService;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Each stock's sessions from IB's contract details, kept for {@link #KEEP} (they list the coming days, holidays
 * included). Used by the trade path to refuse entries while the market is closed, and by DecisionEngine through
 * {@code GET /api/v1/market-data/hours}.
 */
@Slf4j
@Service
public class MarketHoursService {

  static final Duration KEEP = Duration.ofHours(6);
  /** The US stock market's calendar: every traded symbol is a US stock. */
  public static final String US_MARKET = "SPY";
  /** Least time between two background requests for the calendar (when IB keeps failing). */
  static final Duration RETRY = Duration.ofMinutes(1);
  private static final LocalTime REGULAR_OPEN = LocalTime.of(9, 30);
  private static final LocalTime REGULAR_CLOSE = LocalTime.of(16, 0);

  private record Cached(TradingHours hours, Instant fetchedAt) {
  }

  private final ContractService contractService;
  private final IBClient ibClient;
  private final Clock clock;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();
  private final AtomicBoolean refreshing = new AtomicBoolean();
  private volatile Instant lastRefreshAttempt = Instant.EPOCH;

  @Autowired
  public MarketHoursService(ContractService contractService, @Lazy IBClient ibClient) {
    this(contractService, ibClient, Clock.systemUTC());
  }

  MarketHoursService(ContractService contractService, IBClient ibClient, Clock clock) {
    this.contractService = contractService;
    this.ibClient = ibClient;
    this.clock = clock;
  }

  public Instant now() {
    return clock.instant();
  }

  /**
   * The symbol's sessions, from the cache or asked from IB (waiting up to {@code wait}).
   *
   * @throws MarketDataException 503 without IB, 504 when IB doesn't answer in time, 404 for an unknown symbol
   */
  public TradingHours hours(String symbol, Duration wait) {
    String key = symbol.trim().toUpperCase(Locale.ROOT);
    Cached cached = cache.get(key);
    if (cached != null && clock.instant().isBefore(cached.fetchedAt().plus(KEEP))) {
      return cached.hours();
    }
    if (ibClient == null || !ibClient.isConnected()) {
      throw new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "IB Gateway is not connected");
    }
    try {
      return store(key, TradingHours.of(
          contractService.requestContract(key, "STK").get(wait.toMillis(), TimeUnit.MILLISECONDS)));
    } catch (TimeoutException e) {
      throw new MarketDataException(HttpStatus.GATEWAY_TIMEOUT, "IB did not send the contract of " + key + " in "
          + wait.toSeconds() + " s");
    } catch (ExecutionException | CompletionException e) {
      if (e.getCause() instanceof TimeoutException) {
        throw new MarketDataException(HttpStatus.GATEWAY_TIMEOUT, "IB sent no contract for " + key
            + ": unknown symbol, or IB too slow");
      }
      throw new MarketDataException(HttpStatus.BAD_GATEWAY, "Contract lookup for " + key + " failed: "
          + (e.getCause() != null ? e.getCause().getMessage() : e.getMessage()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted while asking IB for " + key);
    }
  }

  private TradingHours store(String key, TradingHours hours) {
    cache.put(key, new Cached(hours, clock.instant()));
    log.info("Trading hours of {} ({}): regular {} session(s), extended {} from IB; next regular: {}", key,
        hours.zone(), hours.regular().size(), hours.extended().size(),
        hours.currentOrNextRegular(clock.instant()).map(Object::toString).orElse("none listed"));
    return hours;
  }

  /**
   * Whether the US stock market's regular session is open at {@code time}, from IB's calendar ({@link #US_MARKET}):
   * holidays and early closes included. Never waits for IB, so a ticker can call it every second: a missing or old
   * calendar is asked for in the background, and until one covering {@code time} is known the answer is Monday to
   * Friday 09:30–16:00 New York.
   */
  public boolean regularSessionOpen(Instant time) {
    Cached cached = cache.get(US_MARKET);
    if (cached == null || !clock.instant().isBefore(cached.fetchedAt().plus(KEEP))) {
      refreshInBackground(US_MARKET);
    }
    if (cached != null && cached.hours().covers(time)) {
      return cached.hours().regularOpen(time);
    }
    return weekdayRegularHours(time);
  }

  /** Monday to Friday 09:30–16:00 New York, holidays unknown: the answer while IB's calendar isn't. */
  public static boolean weekdayRegularHours(Instant time) {
    ZonedDateTime newYork = time.atZone(TradingHours.NEW_YORK);
    DayOfWeek day = newYork.getDayOfWeek();
    LocalTime at = newYork.toLocalTime();
    return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY
        && !at.isBefore(REGULAR_OPEN) && at.isBefore(REGULAR_CLOSE);
  }

  private void refreshInBackground(String key) {
    Instant now = clock.instant();
    if (ibClient == null || !ibClient.isConnected() || now.isBefore(lastRefreshAttempt.plus(RETRY))
        || !refreshing.compareAndSet(false, true)) {
      return;
    }
    lastRefreshAttempt = now;
    try {
      contractService.requestContract(key, "STK").orTimeout(30, TimeUnit.SECONDS).whenComplete((details, error) -> {
        try {
          if (details != null) {
            store(key, TradingHours.of(details));
          } else {
            log.warn("Trading hours of {}: background request failed: {}", key,
                error == null ? "no answer" : error.getMessage());
          }
        } finally {
          refreshing.set(false);
        }
      });
    } catch (RuntimeException e) {
      refreshing.set(false);
      log.warn("Trading hours of {}: background request not sent: {}", key, e.getMessage());
    }
  }

  /** Like {@link #hours}, but empty instead of an error (the caller then decides without them). */
  public Optional<TradingHours> hoursIfKnown(String symbol, Duration wait) {
    try {
      return Optional.of(hours(symbol, wait));
    } catch (RuntimeException e) {
      log.warn("Trading hours of {} unknown: {}", symbol, e.getMessage());
      return Optional.empty();
    }
  }
}
