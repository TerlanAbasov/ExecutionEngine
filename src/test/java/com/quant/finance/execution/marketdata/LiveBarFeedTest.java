package com.quant.finance.execution.marketdata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.dto.api.MarketSubscriptionsDto;
import com.quant.finance.execution.service.NotificationService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class LiveBarFeedTest {

  /** Monday 2026-12-07 10:00:10 New York: regular hours. */
  private static final Instant NOW = Instant.parse("2026-12-07T15:00:10Z");

  private final MutableClock clock = new MutableClock(NOW);
  private final IbMarketDataService marketData = mock(IbMarketDataService.class);
  private final NotificationService notifications = mock(NotificationService.class);
  private final Map<String, IbMarketDataService.StreamListener> listeners = new HashMap<>();
  private final Map<String, Integer> ids = new HashMap<>();
  private final AtomicInteger nextId = new AtomicInteger(100);
  private ApplicationProperties.MarketData config;
  private LiveBarFeed feed;

  @BeforeEach
  void setUp() {
    when(marketData.isConnected()).thenReturn(true);
    when(marketData.openStream(anyString(), any(), any())).thenAnswer(inv -> {
      String key = inv.getArgument(0) + "@" + inv.<BarSize>getArgument(1).label;
      listeners.put(key, inv.getArgument(2));
      ids.put(key, nextId.incrementAndGet());
      return ids.get(key);
    });
    config = new ApplicationProperties.MarketData();
    config.setMaxStreams(3);
    feed = new LiveBarFeed(marketData, notifications, config, clock, new SimpleMeterRegistry(), Runnable::run);
  }

  private static MarketBar bar(String time, double close) {
    return new MarketBar(Instant.parse(time), close - 1, close + 1, close - 2, close, 100);
  }

  /** Subscribes {@code symbols} at 1Min and starts their streams with {@code initial} as the newest history bar. */
  private void streaming(MarketBar initial, String... symbols) {
    feed.replaceSubscriptions(BarSize.MIN1, List.of(symbols), "test");
    feed.reconcile();
    for (String symbol : symbols) {
      IbMarketDataService.StreamListener listener = listeners.get(symbol + "@1Min");
      listener.onBar(initial);
      listener.onReady();
    }
  }

  private List<String> eventNames() {
    return feed.bufferedEvents().stream().map(LiveBarFeed.FeedEvent::name).toList();
  }

  private LiveBarFeed.BarEvent lastBar() {
    List<LiveBarFeed.FeedEvent> events = feed.bufferedEvents();
    return (LiveBarFeed.BarEvent) events.get(events.size() - 1).data();
  }

  @Test
  void opensWhatIsAskedForAndCancelsWhatIsNoLongerWanted() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL", "MSFT");

    feed.replaceSubscriptions(BarSize.MIN1, List.of("MSFT"), "test");
    feed.reconcile();

    verify(marketData).cancelStream(ids.get("AAPL@1Min"));
    verify(marketData, times(2)).openStream(anyString(), eq(BarSize.MIN1), any());
    assertThat(feed.subscriptions().streams()).extracting(MarketSubscriptionsDto.Stream::symbol)
        .containsExactly("MSFT");
  }

  @Test
  void aRestartCancelsTheStreamAndOpensItAgainAtOnce() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");
    int first = ids.get("AAPL@1Min");

    feed.restart("AAPL", BarSize.MIN1, "admin");

    verify(marketData).cancelStream(first);
    verify(marketData, times(2)).openStream(eq("AAPL"), eq(BarSize.MIN1), any());
    assertThat(feed.subscriptions().streams().get(0).state()).isEqualTo("OPENING");
    assertThatThrownBy(() -> feed.restart("MSFT", BarSize.MIN1, "admin"))
        .hasMessageContaining("MSFT is not subscribed at 1Min");
  }

  @Test
  void aStreamStartsFromItsNewestHistoryBarAndSaysItIsStreaming() {
    feed.replaceSubscriptions(BarSize.MIN1, List.of("AAPL"), "test");
    feed.reconcile();
    IbMarketDataService.StreamListener listener = listeners.get("AAPL@1Min");
    listener.onBar(bar("2026-12-07T14:59:00Z", 99));
    listener.onBar(bar("2026-12-07T15:00:00Z", 100)); // still forming at 15:00:10
    listener.onReady();

    assertThat(eventNames()).containsExactly(LiveBarFeed.SUBSCRIBED); // history is not re-sent
    assertThat(feed.subscriptions().streams().get(0).state()).isEqualTo("STREAMING");

    listener.onBar(bar("2026-12-07T15:01:00Z", 101));

    assertThat(eventNames()).containsExactly(LiveBarFeed.SUBSCRIBED, LiveBarFeed.BAR);
    assertThat(lastBar().time()).isEqualTo("2026-12-07T15:00:00Z");
    assertThat(lastBar().close()).isEqualTo(100);
  }

  @Test
  void aBarClosesWhenTheNextStartsOrOnTimeWhicheverComesFirst() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");
    IbMarketDataService.StreamListener listener = listeners.get("AAPL@1Min");
    listener.onBar(bar("2026-12-07T15:00:00Z", 100.5)); // the forming bar again

    clock.set(Instant.parse("2026-12-07T15:01:01Z"));
    feed.tick();
    assertThat(eventNames()).containsExactly(LiveBarFeed.SUBSCRIBED); // within the grace

    clock.set(Instant.parse("2026-12-07T15:01:02Z"));
    feed.tick();
    assertThat(eventNames()).containsExactly(LiveBarFeed.SUBSCRIBED, LiveBarFeed.BAR);
    assertThat(lastBar().close()).isEqualTo(100.5);

    listener.onBar(bar("2026-12-07T15:01:00Z", 102)); // the next bar starts later: not a second close
    assertThat(eventNames()).hasSize(2);
  }

  @Test
  void aChangeToAClosedBarIsSentAsRevised() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");
    IbMarketDataService.StreamListener listener = listeners.get("AAPL@1Min");
    clock.set(Instant.parse("2026-12-07T15:01:05Z"));
    feed.tick();

    listener.onBar(bar("2026-12-07T15:00:00Z", 100)); // same values: nothing to say
    listener.onBar(bar("2026-12-07T15:00:00Z", 99.5));

    assertThat(eventNames()).containsExactly(LiveBarFeed.SUBSCRIBED, LiveBarFeed.BAR, LiveBarFeed.REVISED);
    assertThat(lastBar().close()).isEqualTo(99.5);
  }

  @Test
  void aFailedStreamReopensAfterAGrowingPause() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");

    listeners.get("AAPL@1Min").onFailure(new MarketDataException(HttpStatus.BAD_GATEWAY, "IB error 162"));
    feed.reconcile();
    assertThat(feed.subscriptions().streams().get(0).state()).isEqualTo("RETRYING");
    assertThat(feed.subscriptions().streams().get(0).error()).contains("162");

    clock.advance(Duration.ofSeconds(4));
    feed.reconcile();
    verify(marketData, times(1)).openStream(eq("AAPL"), any(), any());

    clock.advance(Duration.ofSeconds(1));
    feed.reconcile();
    verify(marketData, times(2)).openStream(eq("AAPL"), any(), any());

    listeners.get("AAPL@1Min").onFailure(new MarketDataException(HttpStatus.BAD_GATEWAY, "again"));
    feed.reconcile();
    clock.advance(Duration.ofSeconds(9));
    feed.reconcile();
    verify(marketData, times(2)).openStream(eq("AAPL"), any(), any()); // 10 s now, not 5
  }

  @Test
  void nothingOpensWhileIbIsDisconnected() {
    when(marketData.isConnected()).thenReturn(false);
    feed.replaceSubscriptions(BarSize.MIN1, List.of("AAPL"), "test");

    feed.reconcile();

    verify(marketData, never()).openStream(anyString(), any(), any());
    assertThat(feed.subscriptions().streams().get(0).state()).isEqualTo("WAITING");
  }

  @Test
  void moreStreamsThanAllowedAreRefusedAcrossTimeframes() {
    feed.replaceSubscriptions(BarSize.DAY1, List.of("AAPL", "MSFT"), "test");

    assertThatThrownBy(() -> feed.replaceSubscriptions(BarSize.MIN1, List.of("AAPL", "MSFT"), "test"))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.CONFLICT))
        .hasMessageContaining("at most 3");
  }

  @Test
  void subscriptionsLapseWhenNoClientConnectsInTime() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");

    clock.advance(Duration.ofSeconds(config.getLeaseGraceSeconds() + 1));
    feed.reconcile();

    verify(marketData).cancelStream(ids.get("AAPL@1Min"));
    assertThat(feed.subscriptions().streams()).isEmpty();
  }

  @Test
  void aQuietStreamIsRestartedAndReportedOnlyWhileOthersUpdate() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL", "MSFT");

    clock.advance(Duration.ofSeconds(config.getStaleAfterSeconds() + 1));
    feed.tick();
    assertThat(eventNames()).doesNotContain(LiveBarFeed.STALE); // nothing updates: no stream is to blame

    listeners.get("MSFT@1Min").onBar(bar("2026-12-07T15:05:00Z", 50));
    feed.tick();
    feed.reconcile();

    assertThat(eventNames()).contains(LiveBarFeed.STALE);
    verify(marketData).cancelStream(ids.get("AAPL@1Min"));
    verify(notifications).notify(contains("went quiet for [AAPL @ 1Min]"));
  }

  @Test
  void aStreamThatJustRestartedDoesNotCountAsUpdating() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");
    clock.advance(Duration.ofSeconds(config.getStaleAfterSeconds() / 2));
    feed.replaceSubscriptions(BarSize.MIN1, List.of("AAPL", "MSFT"), "test");
    feed.reconcile();
    listeners.get("MSFT@1Min").onReady(); // opened later, as a restarted stream is

    clock.advance(Duration.ofSeconds(config.getStaleAfterSeconds() / 2 + 1)); // AAPL quiet, MSFT only just ready
    feed.tick();
    feed.reconcile();

    assertThat(eventNames()).doesNotContain(LiveBarFeed.STALE);
    verify(marketData, never()).cancelStream(anyInt());
  }

  @Test
  void noUpdateOnAnyStreamInRegularHoursIsReportedOnceAsAMissingSubscription() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL", "MSFT");

    clock.advance(Duration.ofSeconds(config.getStaleAfterSeconds() + 1));
    feed.tick();
    clock.advance(Duration.ofMinutes(1));
    feed.tick();

    verify(notifications, times(1)).notify(contains("real-time market data subscription"));
    assertThat(eventNames()).doesNotContain(LiveBarFeed.STALE);
  }

  @Test
  void onAMarketHolidayNoUpdateIsNotBlamedOnTheSubscription() {
    MarketHoursService hours = mock(MarketHoursService.class);
    when(hours.regularSessionOpen(any())).thenReturn(false); // IB's calendar: closed (a weekday holiday)
    org.springframework.test.util.ReflectionTestUtils.setField(feed, "marketHours", hours);
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL", "MSFT");

    clock.advance(Duration.ofSeconds(config.getStaleAfterSeconds() + 1));
    feed.tick();

    verify(notifications, never()).notify(contains("real-time market data subscription"));
    assertThat(feed.isRegularHours(clock.instant())).isFalse();
  }

  @Test
  void quietStreamsAreNotBlamedOutsideRegularHours() {
    clock.set(Instant.parse("2026-12-07T22:00:00Z")); // 17:00 New York
    streaming(bar("2026-12-07T21:59:00Z", 100), "AAPL", "MSFT");
    clock.advance(Duration.ofSeconds(config.getStaleAfterSeconds() + 1));
    listeners.get("MSFT@1Min").onBar(bar("2026-12-07T22:05:00Z", 50));

    feed.tick();

    assertThat(eventNames()).doesNotContain(LiveBarFeed.STALE);
  }

  @Test
  void pricesComeFromFreshStreamsAndSnapshotsFillTheRest() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");
    listeners.get("AAPL@1Min").onBar(bar("2026-12-07T15:00:00Z", 100.25));
    when(marketData.latestPrices(List.of("MSFT"))).thenReturn(Map.of("MSFT", 50.0));

    assertThat(feed.latestPrices(List.of("AAPL", "MSFT"))).containsExactly(
        Map.entry("AAPL", 100.25), Map.entry("MSFT", 50.0));

    clock.advance(Duration.ofSeconds(config.getStreamPriceMaxAgeSeconds() + 1));
    when(marketData.latestPrices(List.of("AAPL"))).thenReturn(Map.of("AAPL", 101.0));
    assertThat(feed.latestPrices(List.of("AAPL"))).containsEntry("AAPL", 101.0); // too old: snapshot
  }

  @Test
  void aReconnectGetsWhatItMissedOrAReset() {
    streaming(bar("2026-12-07T15:00:00Z", 100), "AAPL");
    listeners.get("AAPL@1Min").onBar(bar("2026-12-07T15:01:00Z", 101));
    listeners.get("AAPL@1Min").onBar(bar("2026-12-07T15:02:00Z", 102));
    List<LiveBarFeed.FeedEvent> events = feed.bufferedEvents(); // subscribed, bar 15:00, bar 15:01
    String boot = events.get(0).id().split(":")[0];

    assertThat(feed.replayAfter(events.get(0).id())).extracting(LiveBarFeed.FeedEvent::seq).containsExactly(2L, 3L);
    assertThat(feed.replayAfter(events.get(2).id())).isEmpty();
    assertThat(feed.replayAfter(null)).isEmpty();
    assertThat(feed.replayAfter("other:2")).extracting(LiveBarFeed.FeedEvent::name)
        .containsExactly(LiveBarFeed.RESET);

    config.setReplayBufferEvents(2);
    listeners.get("AAPL@1Min").onBar(bar("2026-12-07T15:03:00Z", 103)); // the buffer drops seq 1 and 2
    assertThat(feed.replayAfter(boot + ":1")).extracting(LiveBarFeed.FeedEvent::name)
        .containsExactly(LiveBarFeed.RESET);
    assertThat(feed.replayAfter(boot + ":2")).extracting(LiveBarFeed.FeedEvent::seq).containsExactly(3L, 4L);
  }

  @Test
  void regularHoursAreWeekdaysFromNineThirtyToFourInNewYork() {
    assertThat(MarketHoursService.weekdayRegularHours(Instant.parse("2026-12-07T14:30:00Z"))).isTrue();
    assertThat(MarketHoursService.weekdayRegularHours(Instant.parse("2026-12-07T14:29:59Z"))).isFalse();
    assertThat(MarketHoursService.weekdayRegularHours(Instant.parse("2026-12-07T21:00:00Z"))).isFalse();
    assertThat(MarketHoursService.weekdayRegularHours(Instant.parse("2026-12-05T15:00:00Z"))).isFalse(); // Saturday
  }

  /** A clock the test moves. */
  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void set(Instant instant) {
      now = instant;
    }

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
