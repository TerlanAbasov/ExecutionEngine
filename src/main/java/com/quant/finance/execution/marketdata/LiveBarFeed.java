package com.quant.finance.execution.marketdata;

import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.dto.api.MarketSubscriptionsDto;
import com.quant.finance.execution.service.NotificationService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * IBKR live bars for DecisionEngine, as an adapter: DecisionEngine says which symbols to stream, this keeps an IB
 * keepUpToDate stream open for each, decides when each bar is closed and sends the closed bars to DecisionEngine over
 * server-sent events. DecisionEngine keeps the bar windows (and stores the bars); this keeps only each stream's
 * forming bar and a replay buffer of recent events.
 *
 * <p>Events, each with id {@code <boot>:<seq>} (seq counts up by one per event; boot changes when this app restarts):
 * {@code bar} (a closed bar), {@code revised} (IB changed a bar after it was sent as closed), {@code subscribed} (a
 * stream (re)started: whatever closed while it was down must be backfilled), {@code stale} (a stream went quiet and is
 * being restarted) and {@code reset} (a reconnecting client asked for events no longer buffered: backfill all).
 *
 * <p>Threads: IB's reader thread calls the stream listeners, the ticker closes bars on time and watches for stale
 * streams, the reconciler opens and cancels streams (it waits for IB's pacer) and the publisher writes to the SSE
 * clients. State changes under one lock with no I/O inside it, so IB's reader thread, which also carries every order
 * callback, never waits on a client.
 */
@Slf4j
@Service
public class LiveBarFeed {

  static final String BAR = "bar";
  static final String REVISED = "revised";
  static final String SUBSCRIBED = "subscribed";
  static final String STALE = "stale";
  static final String RESET = "reset";

  private static final LocalTime REGULAR_OPEN = LocalTime.of(9, 30);
  private static final LocalTime REGULAR_CLOSE = LocalTime.of(16, 0);
  private static final Duration HEARTBEAT = Duration.ofSeconds(15);
  private static final Duration STALE_ALERT_EVERY = Duration.ofMinutes(30);

  /** One stream: a symbol at a bar size. */
  record Key(String symbol, BarSize size) {
    @Override
    public String toString() {
      return symbol + " @ " + size.label;
    }
  }

  /** A closed or revised bar as DecisionEngine receives it; {@code time} is the bar's start (ISO-8601, UTC). */
  public record BarEvent(String symbol, String timeframe, String time, double open, double high, double low,
                         double close, double volume) {
    static BarEvent of(Key key, MarketBar bar) {
      return new BarEvent(key.symbol(), key.size().label, bar.time().toString(), bar.open(), bar.high(), bar.low(),
          bar.close(), bar.volume());
    }
  }

  /** A stream that (re)started or went quiet. */
  public record StreamEvent(String symbol, String timeframe, String message) {
  }

  /** Why a reconnecting client must backfill everything. */
  public record ResetEvent(String reason) {
  }

  record FeedEvent(long seq, String id, String name, Object data) {
  }

  private final IbMarketDataService marketData;
  private final NotificationService notifications;
  private final ApplicationProperties.MarketData config;
  private final Clock clock;
  private final Executor publisher;
  private final MeterRegistry meters;
  private final String boot;

  private final Object lock = new Object();
  private final Map<BarSize, Set<String>> desired = new EnumMap<>(BarSize.class);
  /** Concurrent only so the metrics can read it without the lock; changed under the lock. */
  private final Map<Key, Stream> streams = new ConcurrentHashMap<>();
  private final Map<Key, Retry> retries = new HashMap<>();
  private final Map<Key, Meter> ageGauges = new HashMap<>();
  private final ArrayDeque<FeedEvent> buffer = new ArrayDeque<>();
  private final List<Client> clients = new CopyOnWriteArrayList<>();
  private long seq;
  /** When the subscriptions lapse if no client is connected by then; null while a client is connected. */
  private Instant leaseUntil;
  private Instant lastHeartbeat;
  private Instant lastStaleAlert;
  private Instant lastSilentAlert;

  private final Counter updates;
  private final Counter closedBars;
  private final Counter revisedBars;
  private final Counter staleStreams;

  private ScheduledExecutorService ticker;
  private ScheduledExecutorService reconciler;
  private ExecutorService ownPublisher;

  @Autowired
  public LiveBarFeed(IbMarketDataService marketData, NotificationService notifications,
                     ApplicationProperties properties, MeterRegistry meters) {
    this(marketData, notifications, properties.getMarketData(), Clock.systemUTC(), meters,
        Executors.newSingleThreadExecutor(daemon("live-bar-feed-publisher")));
    this.ownPublisher = (ExecutorService) publisher;
  }

  LiveBarFeed(IbMarketDataService marketData, NotificationService notifications,
              ApplicationProperties.MarketData config, Clock clock, MeterRegistry meters, Executor publisher) {
    this.marketData = marketData;
    this.notifications = notifications;
    this.config = config;
    this.clock = clock;
    this.meters = meters;
    this.publisher = publisher;
    this.boot = Long.toString(clock.millis(), 36);
    this.updates = meters.counter("market.data.updates");
    this.closedBars = meters.counter("market.data.bars.closed");
    this.revisedBars = meters.counter("market.data.bars.revised");
    this.staleStreams = meters.counter("market.data.streams.stale");
    Gauge.builder("market.data.streams.open", streams, all -> all.values().stream().filter(s -> s.ready).count())
        .register(meters);
    Gauge.builder("market.data.streams.desired", this, feed -> feed.desiredKeys().size()).register(meters);
    Gauge.builder("market.data.feed.clients", clients, List::size).register(meters);
  }

  @EventListener(ApplicationReadyEvent.class)
  void start() {
    ticker = Executors.newSingleThreadScheduledExecutor(daemon("live-bar-feed-ticker"));
    reconciler = Executors.newSingleThreadScheduledExecutor(daemon("live-bar-feed-reconciler"));
    ticker.scheduleWithFixedDelay(this::safeTick, 1, 1, TimeUnit.SECONDS);
    reconciler.scheduleWithFixedDelay(this::safeReconcile, 2, 2, TimeUnit.SECONDS);
  }

  @PreDestroy
  void stop() {
    if (ticker != null) {
      ticker.shutdownNow();
      reconciler.shutdownNow();
    }
    clients.forEach(client -> client.emitter.complete());
    if (ownPublisher != null) {
      ownPublisher.shutdownNow();
    }
  }

  // ---------------------------------------------------------------- API

  /**
   * Replaces the symbols streamed at {@code size}. Streams open (paced) and close within seconds. Refused with 409
   * when all sizes together would need more than {@code maxStreams} streams.
   */
  public MarketSubscriptionsDto replaceSubscriptions(BarSize size, Collection<String> symbols, String user) {
    Set<String> wanted = new LinkedHashSet<>(symbols.stream().sorted().toList());
    synchronized (lock) {
      int others = 0;
      for (Map.Entry<BarSize, Set<String>> entry : desired.entrySet()) {
        if (entry.getKey() != size) {
          others += entry.getValue().size();
        }
      }
      if (others + wanted.size() > config.getMaxStreams()) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "That needs " + (others + wanted.size())
            + " live streams, but ExecutionEngine opens at most " + config.getMaxStreams()
            + " (application.market-data.max-streams).");
      }
      Set<String> before = desired.getOrDefault(size, Set.of());
      if (wanted.isEmpty()) {
        desired.remove(size);
      } else {
        desired.put(size, wanted);
      }
      if (clients.isEmpty()) {
        leaseUntil = clock.instant().plusSeconds(config.getLeaseGraceSeconds());
      }
      syncAgeGauges();
      if (!before.equals(wanted)) {
        log.info("Live bar subscriptions @ {} set by {}: {} symbol(s) (+{} -{})", size.label, user, wanted.size(),
            wanted.stream().filter(s -> !before.contains(s)).count(),
            before.stream().filter(s -> !wanted.contains(s)).count());
      }
      return subscriptions();
    }
  }

  /**
   * Cancels the subscribed stream of {@code symbol} at {@code size} and opens it again at once, without the usual
   * retry wait: a manual repair for a stream that looks stuck. The client sees "subscribed" when it is back and
   * fills the gap from /bars. 404 when the symbol is not subscribed at that size.
   */
  public String restart(String symbol, BarSize size, String user) {
    Key key = new Key(symbol, size);
    int cancel = -1;
    synchronized (lock) {
      if (!desiredKeys().contains(key)) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND,
            symbol + " is not subscribed at " + size.label + "; only subscribed streams can be restarted.");
      }
      Stream stream = streams.remove(key);
      if (stream != null) {
        stream.fail("restarted by " + user);
        cancel = stream.requestId;
      }
      retries.remove(key);
    }
    if (cancel >= 0) {
      marketData.cancelStream(cancel);
    }
    log.info("Live bar feed: {} restarted by {}", key, user);
    reconcile();
    return "Restarting the IB stream of " + symbol + " at " + size.label + ".";
  }

  /** What is asked for, what is streaming and why the rest is not. */
  public MarketSubscriptionsDto subscriptions() {
    synchronized (lock) {
      List<MarketSubscriptionsDto.Stream> out = new ArrayList<>();
      for (Key key : desiredKeys()) {
        Stream stream = streams.get(key);
        Retry retry = retries.get(key);
        String state;
        if (stream == null) {
          state = retry != null ? "RETRYING" : "WAITING";
        } else {
          state = stream.ready ? "STREAMING" : "OPENING";
        }
        out.add(new MarketSubscriptionsDto.Stream(key.symbol(), key.size().label, state,
            stream == null ? null : stream.lastUpdateAt,
            stream == null || stream.lastClosed == null ? null : stream.lastClosed.time(),
            retry == null ? null : retry.error));
      }
      return new MarketSubscriptionsDto(config.getMaxStreams(), clients.size(), out);
    }
  }

  /** How many streams are open and delivering. */
  public int openStreams() {
    return (int) streams.values().stream().filter(s -> s.ready).count();
  }

  public int maxStreams() {
    return config.getMaxStreams();
  }

  /**
   * The event stream. With {@code lastEventId} (a reconnect) the events after it are replayed first, or a
   * {@code reset} is sent when they are no longer buffered or this app restarted since.
   */
  public SseEmitter connect(String lastEventId) {
    SseEmitter emitter = new SseEmitter(0L);
    Client client = new Client(emitter);
    emitter.onCompletion(() -> drop(client));
    emitter.onTimeout(() -> drop(client));
    emitter.onError(e -> drop(client));
    int replayed;
    synchronized (lock) {
      List<FeedEvent> replay = replayAfter(lastEventId);
      replayed = replay.size();
      clients.add(client);
      leaseUntil = null;
      publisher.execute(() -> replay.forEach(event -> send(client, event)));
    }
    log.info("Live bar feed: client connected (last event {}, replaying {})", lastEventId, replayed);
    return emitter;
  }

  /**
   * Latest price per symbol: a stream's last price when it is fresh, an IB snapshot for the others. Symbols without a
   * price are left out.
   */
  public Map<String, Double> latestPrices(Collection<String> symbols) {
    Instant cutoff = clock.instant().minusSeconds(config.getStreamPriceMaxAgeSeconds());
    Map<String, Double> streamed = new HashMap<>();
    List<String> rest = new ArrayList<>();
    for (String symbol : new LinkedHashSet<>(symbols)) {
      Double price = streamPrice(symbol, cutoff);
      if (price != null) {
        streamed.put(symbol, price);
      } else {
        rest.add(symbol);
      }
    }
    Map<String, Double> snapped = rest.isEmpty() ? Map.of() : marketData.latestPrices(rest);
    Map<String, Double> out = new LinkedHashMap<>();
    for (String symbol : new LinkedHashSet<>(symbols)) {
      Double price = streamed.containsKey(symbol) ? streamed.get(symbol) : snapped.get(symbol);
      if (price != null) {
        out.put(symbol, price);
      }
    }
    return out;
  }

  // ---------------------------------------------------------------- scheduled work

  /** Closes bars whose time is up, sends the heartbeat and restarts streams that went quiet. */
  void tick() {
    Instant now = clock.instant();
    List<Key> stale = new ArrayList<>();
    List<Key> silent;
    synchronized (lock) {
      for (Stream stream : streams.values()) {
        if (stream.isLive() && stream.forming != null && !now.isBefore(closesAt(stream.key, stream.forming))) {
          close(stream);
        }
      }
      if (lastHeartbeat == null || !now.isBefore(lastHeartbeat.plus(HEARTBEAT))) {
        lastHeartbeat = now;
        if (!clients.isEmpty()) {
          publisher.execute(this::heartbeat);
        }
      }
      for (Stream stream : quietStreams(now)) {
        stream.fail("no update for " + config.getStaleAfterSeconds() + " s while other streams were updating");
        staleStreams.increment();
        emit(STALE, new StreamEvent(stream.key.symbol(), stream.key.size().label, stream.error));
        stale.add(stream.key);
      }
      silent = silentStreams(now);
    }
    if (!stale.isEmpty()) {
      log.warn("Live bar feed: restarting quiet stream(s) {}", stale);
      if (lastStaleAlert == null || !now.isBefore(lastStaleAlert.plus(STALE_ALERT_EVERY))) {
        lastStaleAlert = now;
        notifications.notify("⚠️ IB live bars went quiet for " + stale + "; restarting the stream(s).");
      }
    }
    if (!silent.isEmpty() && (lastSilentAlert == null || !now.isBefore(lastSilentAlert.plus(STALE_ALERT_EVERY)))) {
      lastSilentAlert = now;
      String message = "IB sent no live bar update on any stream for " + config.getStaleAfterSeconds()
          + " s in regular hours " + silent + "; is the account's real-time market data subscription for API missing?";
      log.warn("Live bar feed: {}", message);
      notifications.notify("⚠️ " + message);
    }
  }

  /**
   * Brings the open streams in line with the subscriptions: cancels unwanted and failed ones, opens missing ones
   * (paced, failed ones after a growing wait), and lets the subscriptions lapse once no client has been connected for
   * leaseGraceSeconds.
   */
  void reconcile() {
    Instant now = clock.instant();
    List<Integer> toCancel = new ArrayList<>();
    List<Stream> toOpen = new ArrayList<>();
    boolean connected = marketData.isConnected();
    synchronized (lock) {
      if (clients.isEmpty() && leaseUntil != null && now.isAfter(leaseUntil) && !desired.isEmpty()) {
        log.info("Live bar feed: no client for {} s; dropping the subscriptions", config.getLeaseGraceSeconds());
        desired.clear();
        syncAgeGauges();
      }
      Set<Key> wanted = desiredKeys();
      for (Iterator<Stream> it = streams.values().iterator(); it.hasNext(); ) {
        Stream stream = it.next();
        if (!stream.ready && !stream.failed && stream.requestId >= 0
            && now.isAfter(stream.openedAt.plusSeconds(config.getHistoricalTimeoutSeconds()))) {
          stream.fail("IB did not start the stream within " + config.getHistoricalTimeoutSeconds() + " s");
        }
        boolean isWanted = wanted.contains(stream.key);
        if (isWanted && !stream.failed) {
          continue;
        }
        it.remove();
        if (stream.requestId >= 0) {
          toCancel.add(stream.requestId);
        }
        if (isWanted) {
          retryLater(stream.key, stream.error, now);
        } else {
          retries.remove(stream.key);
          log.info("Live bar feed: {} no longer wanted; stream cancelled", stream.key);
        }
      }
      retries.keySet().retainAll(wanted);
      if (connected) {
        for (Key key : wanted) {
          if (streams.size() >= config.getMaxStreams()) {
            break;
          }
          Retry retry = retries.get(key);
          if (streams.containsKey(key) || (retry != null && now.isBefore(retry.at))) {
            continue;
          }
          Stream stream = new Stream(key, now);
          streams.put(key, stream);
          toOpen.add(stream);
        }
      }
    }
    toCancel.forEach(marketData::cancelStream);
    for (Stream stream : toOpen) {
      try {
        stream.requestId = marketData.openStream(stream.key.symbol(), stream.key.size(), stream);
      } catch (RuntimeException e) {
        log.warn("Live bar feed: could not open {}: {}", stream.key, e.getMessage());
        synchronized (lock) {
          stream.fail(e.getMessage());
        }
      }
    }
  }

  private void safeTick() {
    try {
      tick();
    } catch (RuntimeException e) {
      log.error("Live bar feed: tick failed", e);
    }
  }

  private void safeReconcile() {
    try {
      reconcile();
    } catch (RuntimeException e) {
      log.error("Live bar feed: reconcile failed", e);
    }
  }

  // ---------------------------------------------------------------- stream handling (under the lock)

  private void onReady(Stream stream) {
    Instant now = clock.instant();
    stream.ready = true;
    stream.lastUpdateAt = now;
    MarketBar last = stream.initialLast;
    if (last != null) {
      stream.lastPrice = last.close();
      if (now.isBefore(closesAt(stream.key, last))) {
        stream.forming = last;
      } else {
        stream.lastClosed = last;
      }
    }
    retries.remove(stream.key);
    log.info("Live bar feed: {} streaming (requestId={})", stream.key, stream.requestId);
    emit(SUBSCRIBED, new StreamEvent(stream.key.symbol(), stream.key.size().label, "streaming"));
  }

  private void onBar(Stream stream, MarketBar bar) {
    if (!stream.ready) { // the initial history: only its newest bar matters
      if (stream.initialLast == null || !bar.time().isBefore(stream.initialLast.time())) {
        stream.initialLast = bar;
      }
      return;
    }
    updates.increment();
    stream.lastUpdateAt = clock.instant();
    stream.lastIbUpdateAt = stream.lastUpdateAt;
    stream.lastPrice = bar.close();
    log.debug("Live bar update {}: time={} O={} H={} L={} C={} V={}", stream.key, bar.time(), bar.open(),
        bar.high(), bar.low(), bar.close(), bar.volume());
    MarketBar forming = stream.forming;
    if (forming != null && bar.time().equals(forming.time())) {
      stream.forming = bar;
    } else if (forming != null && bar.time().isAfter(forming.time())) {
      close(stream);
      stream.forming = bar;
    } else if (stream.lastClosed != null && !bar.time().isAfter(stream.lastClosed.time())) {
      if (bar.time().equals(stream.lastClosed.time()) && !bar.equals(stream.lastClosed)) {
        stream.lastClosed = bar;
        revisedBars.increment();
        emit(REVISED, BarEvent.of(stream.key, bar));
      }
    } else if (forming == null) {
      stream.forming = bar;
    }
  }

  private void close(Stream stream) {
    stream.lastClosed = stream.forming;
    stream.forming = null;
    closedBars.increment();
    log.debug("Live bar closed {}: {}", stream.key, stream.lastClosed);
    emit(BAR, BarEvent.of(stream.key, stream.lastClosed));
  }

  private Instant closesAt(Key key, MarketBar bar) {
    return key.size().end(bar.time()).plusSeconds(config.getCloseGraceSeconds());
  }

  /**
   * Live streams quiet for staleAfterSeconds in regular hours while another stream had an update from IB within that
   * time. A stream that just (re)started does not count as updating: otherwise, with no updates at all, the streams
   * restarted in turn would keep blaming each other and restart forever.
   */
  private List<Stream> quietStreams(Instant now) {
    if (!isRegularHours(now)) {
      return List.of();
    }
    Instant cutoff = now.minusSeconds(config.getStaleAfterSeconds());
    List<Stream> live = streams.values().stream().filter(Stream::isLive).toList();
    boolean marketMoving = live.stream().anyMatch(s -> s.lastIbUpdateAt != null && s.lastIbUpdateAt.isAfter(cutoff));
    if (!marketMoving) {
      return List.of(); // nothing updates: a holiday or a feed IB doesn't update, not one broken stream
    }
    return live.stream().filter(s -> !s.lastUpdateAt.isAfter(cutoff)).toList();
  }

  /**
   * In regular hours, every live stream when none had an update from IB for staleAfterSeconds since it started or
   * last updated (a holiday, or IB sends history but no updates, as it does without a real-time subscription).
   */
  private List<Key> silentStreams(Instant now) {
    if (!isRegularHours(now)) {
      return List.of();
    }
    Instant cutoff = now.minusSeconds(config.getStaleAfterSeconds());
    List<Stream> live = streams.values().stream().filter(Stream::isLive).toList();
    if (live.isEmpty() || live.stream().anyMatch(s -> s.lastUpdateAt.isAfter(cutoff))) {
      return List.of();
    }
    return live.stream().map(s -> s.key).sorted(Comparator.comparing(Key::toString)).toList();
  }

  public static boolean isRegularHours(Instant now) {
    ZonedDateTime newYork = now.atZone(IbMarketDataService.NEW_YORK);
    DayOfWeek day = newYork.getDayOfWeek();
    LocalTime time = newYork.toLocalTime();
    return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY
        && !time.isBefore(REGULAR_OPEN) && time.isBefore(REGULAR_CLOSE);
  }

  private void retryLater(Key key, String error, Instant now) {
    Retry previous = retries.get(key);
    long delay = previous == null
        ? config.getResubscribeDelaySeconds()
        : Math.min(config.getResubscribeMaxDelaySeconds(), previous.delaySeconds * 2);
    retries.put(key, new Retry(now.plusSeconds(delay), delay, error));
    log.warn("Live bar feed: {} failed ({}); retrying in {} s", key, error, delay);
  }

  private Double streamPrice(String symbol, Instant cutoff) {
    for (BarSize size : BarSize.values()) {
      Stream stream = streams.get(new Key(symbol, size));
      if (stream != null && stream.isLive() && stream.lastPrice > 0 && stream.lastUpdateAt.isAfter(cutoff)) {
        return stream.lastPrice;
      }
    }
    return null;
  }

  private Set<Key> desiredKeys() {
    Set<Key> keys = new LinkedHashSet<>();
    desired.forEach((size, symbols) -> symbols.forEach(symbol -> keys.add(new Key(symbol, size))));
    return keys;
  }

  /** One "age of the newest update" gauge per wanted stream. */
  private void syncAgeGauges() {
    Set<Key> wanted = desiredKeys();
    for (Iterator<Map.Entry<Key, Meter>> it = ageGauges.entrySet().iterator(); it.hasNext(); ) {
      Map.Entry<Key, Meter> entry = it.next();
      if (!wanted.contains(entry.getKey())) {
        meters.remove(entry.getValue());
        it.remove();
      }
    }
    for (Key key : wanted) {
      ageGauges.computeIfAbsent(key, k -> Gauge.builder("market.data.stream.age.seconds", this, f -> f.ageSeconds(k))
          .tag("symbol", k.symbol()).tag("timeframe", k.size().label).register(meters));
    }
  }

  private double ageSeconds(Key key) {
    Stream stream = streams.get(key);
    Instant last = stream == null ? null : stream.lastUpdateAt;
    return last == null ? Double.NaN : Duration.between(last, clock.instant()).toMillis() / 1000.0;
  }

  // ---------------------------------------------------------------- events and clients

  private void emit(String name, Object data) {
    seq++;
    FeedEvent event = new FeedEvent(seq, boot + ":" + seq, name, data);
    buffer.addLast(event);
    while (buffer.size() > config.getReplayBufferEvents()) {
      buffer.removeFirst();
    }
    if (!clients.isEmpty()) {
      List<Client> targets = List.copyOf(clients);
      publisher.execute(() -> targets.forEach(client -> send(client, event)));
    }
  }

  /** The buffered events, oldest first (for tests). */
  List<FeedEvent> bufferedEvents() {
    synchronized (lock) {
      return List.copyOf(buffer);
    }
  }

  /** The events a client that last saw {@code lastEventId} missed, or one reset when they can't be replayed. */
  List<FeedEvent> replayAfter(String lastEventId) {
    if (lastEventId == null || lastEventId.isBlank()) {
      return List.of(); // a fresh client backfills on its own
    }
    int colon = lastEventId.indexOf(':');
    long lastSeq;
    try {
      lastSeq = Long.parseLong(lastEventId.substring(colon + 1).trim());
    } catch (NumberFormatException e) {
      return List.of(reset("unreadable Last-Event-ID " + lastEventId));
    }
    if (colon < 0 || !boot.equals(lastEventId.substring(0, colon).trim()) || lastSeq > seq) {
      return List.of(reset("ExecutionEngine restarted"));
    }
    long oldest = buffer.isEmpty() ? seq + 1 : buffer.peekFirst().seq();
    if (lastSeq + 1 < oldest) {
      return List.of(reset("events after " + lastEventId + " are no longer buffered"));
    }
    return buffer.stream().filter(event -> event.seq() > lastSeq).toList();
  }

  /** Not buffered: it carries the current id so the client goes on from here. */
  private FeedEvent reset(String reason) {
    return new FeedEvent(seq, boot + ":" + seq, RESET, new ResetEvent(reason));
  }

  private void send(Client client, FeedEvent event) {
    try {
      synchronized (client) {
        client.emitter.send(SseEmitter.event().id(event.id()).name(event.name())
            .data(event.data(), MediaType.APPLICATION_JSON));
      }
    } catch (IOException | IllegalStateException e) {
      drop(client);
      client.emitter.completeWithError(e);
    }
  }

  private void heartbeat() {
    for (Client client : clients) {
      try {
        synchronized (client) {
          client.emitter.send(SseEmitter.event().comment("ping"));
        }
      } catch (IOException | IllegalStateException e) {
        drop(client);
        client.emitter.completeWithError(e);
      }
    }
  }

  private void drop(Client client) {
    synchronized (lock) {
      if (clients.remove(client)) {
        log.info("Live bar feed: client disconnected");
        if (clients.isEmpty()) {
          leaseUntil = clock.instant().plusSeconds(config.getLeaseGraceSeconds());
        }
      }
    }
  }

  private static java.util.concurrent.ThreadFactory daemon(String name) {
    return runnable -> {
      Thread thread = new Thread(runnable, name);
      thread.setDaemon(true);
      return thread;
    };
  }

  private record Retry(Instant at, long delaySeconds, String error) {
  }

  private static final class Client {
    final SseEmitter emitter;

    Client(SseEmitter emitter) {
      this.emitter = emitter;
    }
  }

  /** One IB stream; its callbacks come on IB's reader thread and only change state under the lock. */
  private final class Stream implements IbMarketDataService.StreamListener {
    final Key key;
    final Instant openedAt;
    volatile int requestId = -1;
    boolean ready;
    boolean failed;
    String error;
    MarketBar initialLast;
    MarketBar forming;
    MarketBar lastClosed;
    /** When it became ready or last had an update from IB. */
    volatile Instant lastUpdateAt;
    /** When it last had an update from IB; null until the first. */
    volatile Instant lastIbUpdateAt;
    volatile double lastPrice;

    Stream(Key key, Instant openedAt) {
      this.key = key;
      this.openedAt = openedAt;
    }

    boolean isLive() {
      return ready && !failed;
    }

    void fail(String reason) {
      failed = true;
      error = reason;
    }

    private boolean isCurrent() {
      return streams.get(key) == this && !failed;
    }

    @Override
    public void onBar(MarketBar bar) {
      synchronized (lock) {
        if (isCurrent()) {
          LiveBarFeed.this.onBar(this, bar);
        }
      }
    }

    @Override
    public void onReady() {
      synchronized (lock) {
        if (isCurrent()) {
          LiveBarFeed.this.onReady(this);
        }
      }
    }

    @Override
    public void onFailure(MarketDataException failure) {
      synchronized (lock) {
        if (isCurrent()) {
          fail(failure.getMessage());
        }
      }
    }
  }
}
