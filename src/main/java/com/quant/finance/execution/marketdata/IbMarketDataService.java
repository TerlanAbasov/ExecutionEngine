package com.quant.finance.execution.marketdata;

import com.ib.client.Bar;
import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.EClientSocket;
import com.ib.client.TickType;
import com.ib.client.Types;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.service.ContractService;
import com.quant.finance.execution.util.EngineUtil;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * IB market data for DecisionEngine: historical bars (chunked and paced), keepUpToDate bar streams (opened for
 * {@link LiveBarFeed}, which turns them into closed bars) and latest prices from snapshots. IB answers on its reader
 * thread through EWrapperImpl, which hands every market-data callback to the on* methods here; a requesting thread
 * waits on a future keyed by the request id, a stream's callbacks go straight to its {@link StreamListener}.
 */
@Slf4j
@Service
public class IbMarketDataService {

  static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
  private static final DateTimeFormatter IB_END_TIME =
      DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss").withZone(ZoneOffset.UTC);
  /** Epoch seconds for intraday bars, yyyyMMdd for daily ones. */
  private static final int FORMAT_DATE_EPOCH = 2;
  private static final int MAX_SNAPSHOTS_AT_ONCE = 50;
  private static final Duration RETIRED_ID_MEMORY = Duration.ofMinutes(10);

  private static final int NO_SECURITY_DEFINITION = 200;
  private static final int HISTORICAL_SERVICE_ERROR = 162;
  private static final List<Integer> NOT_SUBSCRIBED = List.of(354, 10089, 10090, 10168);
  private static final List<Integer> NOT_CONNECTED = List.of(504, 1100);

  private final IBClient ibClient;
  private final ContractService contractService;
  private final ApplicationProperties.MarketData config;
  private final Clock clock;
  private final IbPacer.Sleeper sleeper;
  private final IbPacer pacer;

  private final Map<Integer, HistoricalRequest> historical = new ConcurrentHashMap<>();
  private final Map<Integer, StreamListener> streams = new ConcurrentHashMap<>();
  /** "SYMBOL @ size" per open stream, so stream logs name the ticker. */
  private final Map<Integer, String> streamNames = new ConcurrentHashMap<>();
  private final Map<Integer, SnapshotRequest> snapshots = new ConcurrentHashMap<>();
  /** Ids this service gave up on (timed out, cancelled): IB's late answers to them are ignored, not reported. */
  private final Map<Integer, Instant> retired = new ConcurrentHashMap<>();

  @Autowired
  public IbMarketDataService(@Lazy IBClient ibClient, ContractService contractService,
                             ApplicationProperties properties) {
    this(ibClient, contractService, properties.getMarketData(), Clock.systemUTC(), Thread::sleep);
  }

  IbMarketDataService(IBClient ibClient, ContractService contractService, ApplicationProperties.MarketData config,
                      Clock clock, IbPacer.Sleeper sleeper) {
    this.ibClient = ibClient;
    this.contractService = contractService;
    this.config = config;
    this.clock = clock;
    this.sleeper = sleeper;
    this.pacer = new IbPacer(config.getMaxRequestsPerWindow(), Duration.ofSeconds(config.getWindowSeconds()),
        clock, sleeper);
  }

  /**
   * What a keepUpToDate stream reports. Called on IB's reader thread, which also carries every order callback: an
   * implementation must return at once (no I/O, no waiting).
   */
  public interface StreamListener {

    /** A bar of the initial history, then every update: the forming bar again (same time) or a new one. */
    void onBar(MarketBar bar);

    /** The initial history is complete; updates follow. */
    void onReady();

    /** The stream is gone (IB error or lost connection); no more calls follow. */
    void onFailure(MarketDataException failure);
  }

  // ---------------------------------------------------------------- API

  /** Bars with {@code from <= time < to}, oldest first. At 1Min one call spans at most maxIntradayDaysPerCall. */
  public List<MarketBar> historicalBars(String symbol, BarSize size, Instant from, Instant to) {
    if (!from.isBefore(to)) {
      throw new IllegalArgumentException("from must be before to");
    }
    if (size == BarSize.MIN1) {
      long days = (long) Math.ceil(Duration.between(from, to).toMinutes() / (24 * 60.0));
      if (days > config.getMaxIntradayDaysPerCall()) {
        throw new IllegalArgumentException("At most " + config.getMaxIntradayDaysPerCall()
            + " days of 1Min bars per call (asked for " + days + "); ask in smaller ranges");
      }
    }
    requireConnected();
    return fetch(contract(symbol), size, from, to);
  }

  /**
   * Opens a keepUpToDate stream of {@code symbol}'s bars: it starts with {@link BarSize#streamDuration} of history,
   * then follows the forming bar. Waits for the pacer, not for IB's answer, which arrives through {@code listener}.
   *
   * @return the stream's request id, for {@link #cancelStream(int)}
   */
  public int openStream(String symbol, BarSize size, StreamListener listener) {
    requireConnected();
    awaitPacer();
    int id = EngineUtil.nextRequestId();
    streams.put(id, listener);
    streamNames.put(id, symbol + " @ " + size.label);
    try {
      socket().reqHistoricalData(id, contract(symbol), "", size.streamDuration, size.ibSetting, "TRADES",
          config.isUseRth() ? 1 : 0, FORMAT_DATE_EPOCH, true, Collections.emptyList());
    } catch (RuntimeException e) {
      streams.remove(id);
      streamNames.remove(id);
      throw e;
    }
    log.info("IB stream of {} @ {} requested (requestId={}, {})", symbol, size.label, id, size.streamDuration);
    return id;
  }

  /** Stops a stream; IB's late answers to it are ignored. Does nothing for an unknown or failed stream. */
  public void cancelStream(int requestId) {
    streamNames.remove(requestId);
    if (streams.remove(requestId) == null) {
      return;
    }
    retire(requestId);
    if (isConnected()) {
      try {
        socket().cancelHistoricalData(requestId);
      } catch (RuntimeException e) {
        log.warn("Could not cancel IB stream {}: {}", requestId, e.getMessage());
      }
    }
  }

  /** Latest traded price per symbol (last trade, else delayed last, else the close); symbols without one are left out. */
  public Map<String, Double> latestPrices(Collection<String> symbols) {
    Map<String, Double> out = new LinkedHashMap<>();
    if (symbols.isEmpty()) {
      return out;
    }
    requireConnected();
    socket().reqMarketDataType(config.getMarketDataType());
    List<String> unique = List.copyOf(new LinkedHashSet<>(symbols));
    for (int start = 0; start < unique.size(); start += MAX_SNAPSHOTS_AT_ONCE) {
      Map<String, SnapshotRequest> batch = new LinkedHashMap<>();
      for (String symbol : unique.subList(start, Math.min(unique.size(), start + MAX_SNAPSHOTS_AT_ONCE))) {
        SnapshotRequest snapshot = new SnapshotRequest(EngineUtil.nextRequestId());
        snapshots.put(snapshot.id, snapshot);
        batch.put(symbol, snapshot);
        socket().reqMktData(snapshot.id, contract(symbol), "", true, false, null);
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.getSnapshotTimeoutSeconds());
      for (Map.Entry<String, SnapshotRequest> entry : batch.entrySet()) {
        SnapshotRequest snapshot = entry.getValue();
        try {
          snapshot.done.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException e) {
          retire(snapshot.id);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted while waiting for prices");
        } finally {
          snapshots.remove(snapshot.id);
        }
        Double price = snapshot.best();
        if (price != null) {
          out.put(entry.getKey(), price);
        } else {
          log.warn("No IB price for {}{}", entry.getKey(), snapshot.error == null ? "" : ": " + snapshot.error);
        }
      }
    }
    return out;
  }

  public boolean isConnected() {
    try {
      return ibClient.getEClientSocket() != null && ibClient.isConnected();
    } catch (RuntimeException e) {
      return false;
    }
  }

  // ---------------------------------------------------------------- IB callbacks (reader thread)

  public void onHistoricalData(int requestId, Bar bar) {
    HistoricalRequest request = historical.get(requestId);
    StreamListener stream = request == null ? streams.get(requestId) : null;
    if (request == null && stream == null) {
      return;
    }
    MarketBar parsed = toMarketBar(requestId, bar);
    if (parsed == null) {
      return;
    }
    if (request != null) {
      request.bars.add(parsed);
    } else {
      stream.onBar(parsed);
    }
  }

  public void onHistoricalDataEnd(int requestId) {
    HistoricalRequest request = historical.get(requestId);
    if (request != null) {
      request.done.complete(List.copyOf(request.bars));
      return;
    }
    StreamListener stream = streams.get(requestId);
    if (stream != null) {
      stream.onReady();
    }
  }

  /** keepUpToDate: the forming bar again (same time) or a new one. */
  public void onHistoricalDataUpdate(int requestId, Bar bar) {
    StreamListener stream = streams.get(requestId);
    if (stream == null) {
      log.info("IB bar update for closed stream {} ignored: time={} close={}", requestId, bar.time(), bar.close());
      return;
    }
    MarketBar parsed = toMarketBar(requestId, bar);
    if (parsed != null) {
      log.info("IB bar update {} (requestId={}): time={} O={} H={} L={} C={} V={}", streamNames.get(requestId),
          requestId, parsed.time(), parsed.open(), parsed.high(), parsed.low(), parsed.close(), parsed.volume());
      stream.onBar(parsed);
    }
  }

  public void onTickPrice(int requestId, int field, double price) {
    SnapshotRequest snapshot = snapshots.get(requestId);
    if (snapshot != null && price > 0) {
      snapshot.tick(TickType.get(field), price);
    }
  }

  public void onTickSnapshotEnd(int requestId) {
    SnapshotRequest snapshot = snapshots.get(requestId);
    if (snapshot != null) {
      snapshot.done.complete(null);
    }
  }

  /**
   * An IB error for request {@code id}.
   *
   * @return true when the id belongs to this service (the caller should then not treat it as an order's error)
   */
  public boolean onError(int id, int code, String message) {
    if (id <= 0) {
      return false;
    }
    HistoricalRequest request = historical.get(id);
    StreamListener stream = streams.get(id);
    SnapshotRequest snapshot = snapshots.get(id);
    if (request == null && stream == null && snapshot == null) {
      if (retired.containsKey(id)) {
        log.debug("IB answered retired market-data request {}: {} {}", id, code, message);
        return true;
      }
      return false;
    }
    if (isWarning(code)) {
      log.info("IB market-data notice for request {}: {} {}", id, code, message);
      return true;
    }
    if (request != null) {
      if (isNoData(code, message)) {
        request.done.complete(List.copyOf(request.bars));
      } else {
        request.done.completeExceptionally(toException(code, message));
      }
    }
    if (stream != null && streams.remove(id, stream)) {
      log.warn("IB stream {} ({}) stopped: {} {}", id, streamNames.remove(id), code, message);
      stream.onFailure(toException(code, message));
    }
    if (snapshot != null) {
      snapshot.error = code + " " + message;
      snapshot.done.complete(null);
    }
    return true;
  }

  /** The gateway connection dropped (or came back without its data): every open request and stream is gone. */
  public void onConnectionLost(String reason) {
    if (historical.isEmpty() && streams.isEmpty() && snapshots.isEmpty()) {
      return;
    }
    log.warn("IB connection lost ({}): failing {} historical request(s), dropping {} stream(s)",
        reason, historical.size(), streams.size());
    MarketDataException failure =
        new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "IB connection lost: " + reason);
    historical.values().forEach(request -> request.done.completeExceptionally(failure));
    snapshots.values().forEach(snapshot -> snapshot.done.complete(null));
    for (Integer id : List.copyOf(streams.keySet())) {
      StreamListener stream = streams.remove(id);
      streamNames.remove(id);
      if (stream != null) {
        stream.onFailure(failure);
      }
    }
  }

  @Scheduled(fixedDelay = 60_000)
  public void forgetRetiredIds() {
    retired.values().removeIf(at -> at.isBefore(clock.instant().minus(RETIRED_ID_MEMORY)));
  }

  // ---------------------------------------------------------------- internals

  private List<MarketBar> fetch(Contract contract, BarSize size, Instant from, Instant to) {
    TreeMap<Instant, MarketBar> out = new TreeMap<>();
    Instant keepFrom = from;
    if (size == BarSize.DAY1) {
      keepFrom = from.atZone(NEW_YORK).toLocalDate().atStartOfDay(NEW_YORK).toInstant(); // a daily bar starts at midnight
      for (MarketBar bar : request(contract, to, dailyDuration(from, to), size)) {
        out.put(bar.time(), bar);
      }
    } else {
      Instant end = to;
      while (end.isAfter(from)) {
        Instant start = end.minus(Duration.ofDays(1));
        if (start.isBefore(from)) {
          start = from;
        }
        if (!isWeekend(start, end)) {
          long seconds = Duration.between(start, end).toSeconds();
          for (MarketBar bar : request(contract, end, seconds + " S", size)) {
            out.put(bar.time(), bar);
          }
        }
        end = start;
      }
    }
    return new ArrayList<>(out.subMap(keepFrom, true, to, false).values());
  }

  /** Retries pacing violations after a pause; any other failure is thrown as it is. */
  private List<MarketBar> request(Contract contract, Instant end, String duration, BarSize size) {
    for (int attempt = 0; ; attempt++) {
      try {
        return requestOnce(contract, end, duration, size);
      } catch (MarketDataException e) {
        if (!e.isPacingViolation() || attempt >= config.getPacingRetries()) {
          throw e;
        }
        log.warn("IB pacing violation for {}; retrying in {}s", contract.symbol(), config.getPacingRetryDelaySeconds());
        pause(TimeUnit.SECONDS.toMillis(config.getPacingRetryDelaySeconds()));
      }
    }
  }

  private List<MarketBar> requestOnce(Contract contract, Instant end, String duration, BarSize size) {
    awaitPacer();
    int id = EngineUtil.nextRequestId();
    HistoricalRequest request = new HistoricalRequest();
    historical.put(id, request);
    try {
      log.debug("IB historical {} {} ending {} over {} (requestId={})", contract.symbol(), size.label, end, duration, id);
      socket().reqHistoricalData(id, contract, IB_END_TIME.format(end), duration, size.ibSetting, "TRADES",
          config.isUseRth() ? 1 : 0, FORMAT_DATE_EPOCH, false, Collections.emptyList());
      return await(request.done, id, "historical bars for " + contract.symbol());
    } finally {
      historical.remove(id);
    }
  }

  /** Waits for IB's answer; on timeout cancels the request. */
  private <T> T await(CompletableFuture<T> future, int requestId, String what) {
    try {
      return future.get(config.getHistoricalTimeoutSeconds(), TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      retire(requestId);
      try {
        socket().cancelHistoricalData(requestId);
      } catch (RuntimeException ignored) {
        // the timeout is the error worth reporting
      }
      throw new MarketDataException(HttpStatus.GATEWAY_TIMEOUT,
          "IB did not answer " + what + " within " + config.getHistoricalTimeoutSeconds() + "s");
    } catch (ExecutionException e) {
      if (e.getCause() instanceof MarketDataException failure) {
        throw failure;
      }
      throw new MarketDataException(HttpStatus.BAD_GATEWAY, "IB request for " + what + " failed: " + e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted while waiting for " + what);
    }
  }

  private void awaitPacer() {
    try {
      pacer.acquire();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted while waiting to call IB");
    }
  }

  private void pause(long millis) {
    try {
      sleeper.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted while waiting to call IB");
    }
  }

  private void retire(int requestId) {
    retired.put(requestId, clock.instant());
  }

  private void requireConnected() {
    if (!isConnected()) {
      throw new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, "ExecutionEngine is not connected to the IB gateway");
    }
  }

  private EClientSocket socket() {
    return ibClient.getEClientSocket();
  }

  private Contract contract(String symbol) {
    return contractService.buildContract(symbol, Types.SecType.STK);
  }

  /** IB's duration string for daily bars covering {@code from..to}: days up to a year, whole years beyond. */
  static String dailyDuration(Instant from, Instant to) {
    long days = (long) Math.ceil(Duration.between(from, to).toHours() / 24.0) + 1;
    return days <= 365 ? days + " D" : (long) Math.ceil(days / 365.0) + " Y";
  }

  /** Both ends of the chunk fall on a New York Saturday or Sunday: there are no bars to ask for. */
  static boolean isWeekend(Instant start, Instant end) {
    return isWeekendDay(start) && isWeekendDay(end.minusSeconds(1));
  }

  private static boolean isWeekendDay(Instant instant) {
    return switch (instant.atZone(NEW_YORK).getDayOfWeek()) {
      case SATURDAY, SUNDAY -> true;
      default -> false;
    };
  }

  /** With formatDate=2: epoch seconds for intraday bars, yyyyMMdd (New York trading day) for daily ones. */
  static Instant parseBarTime(String raw) {
    String token = raw.trim().split("\\s+")[0];
    if (token.length() == 8) {
      return LocalDate.parse(token, DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay(NEW_YORK).toInstant();
    }
    return Instant.ofEpochSecond(Long.parseLong(token));
  }

  private static MarketBar toMarketBar(int requestId, Bar bar) {
    try {
      Decimal volume = bar.volume();
      return new MarketBar(parseBarTime(bar.time()), bar.open(), bar.high(), bar.low(), bar.close(),
          Decimal.isValid(volume) ? volume.value().doubleValue() : 0);
    } catch (RuntimeException e) {
      log.warn("Unreadable IB bar for request {}: time='{}' ({})", requestId, bar.time(), e.getMessage());
      return null;
    }
  }

  private static boolean isWarning(int code) {
    return (code >= 2100 && code < 2200) || code == 10167;
  }

  private static boolean isNoData(int code, String message) {
    return code == HISTORICAL_SERVICE_ERROR && lower(message).contains("no data");
  }

  static MarketDataException toException(int code, String message) {
    String text = "IB error " + code + ": " + message;
    if (code == NO_SECURITY_DEFINITION) {
      return new MarketDataException(HttpStatus.NOT_FOUND, text);
    }
    if (code == HISTORICAL_SERVICE_ERROR && lower(message).contains("pacing violation")) {
      return MarketDataException.pacing(text);
    }
    if (NOT_SUBSCRIBED.contains(code)) {
      return new MarketDataException(HttpStatus.FAILED_DEPENDENCY, text + " (market data subscription missing?)");
    }
    if (NOT_CONNECTED.contains(code)) {
      return new MarketDataException(HttpStatus.SERVICE_UNAVAILABLE, text);
    }
    return new MarketDataException(HttpStatus.BAD_GATEWAY, text);
  }

  private static String lower(String message) {
    return message == null ? "" : message.toLowerCase(Locale.ROOT);
  }

  private static final class HistoricalRequest {
    final List<MarketBar> bars = Collections.synchronizedList(new ArrayList<>());
    final CompletableFuture<List<MarketBar>> done = new CompletableFuture<>();
  }

  private static final class SnapshotRequest {
    final int id;
    final CompletableFuture<Void> done = new CompletableFuture<>();
    volatile double last;
    volatile double delayedLast;
    volatile double close;
    volatile String error;

    SnapshotRequest(int id) {
      this.id = id;
    }

    void tick(TickType type, double price) {
      switch (type) {
        case LAST -> {
          last = price;
          done.complete(null); // the last trade is what we came for; the rest of the snapshot isn't needed
        }
        case DELAYED_LAST -> delayedLast = price;
        case CLOSE, DELAYED_CLOSE -> close = price;
        default -> {
          // bid/ask/high/low are not used
        }
      }
    }

    Double best() {
      if (last > 0) {
        return last;
      }
      if (delayedLast > 0) {
        return delayedLast;
      }
      return close > 0 ? close : null;
    }
  }
}
