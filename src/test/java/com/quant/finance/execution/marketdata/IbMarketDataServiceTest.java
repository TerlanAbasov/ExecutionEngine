package com.quant.finance.execution.marketdata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.Bar;
import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.EClientSocket;
import com.ib.client.TickType;
import com.ib.client.Types;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.service.ContractService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class IbMarketDataServiceTest {

  /** Monday 2026-12-07 10:00 New York. */
  private static final Instant NOW = Instant.parse("2026-12-07T15:00:00Z");

  private EClientSocket socket;
  private IBClient ibClient;
  private ApplicationProperties.MarketData config;
  private final List<Long> sleeps = new ArrayList<>();
  private IbMarketDataService service;

  @BeforeEach
  void setUp() {
    socket = mock(EClientSocket.class);
    ibClient = mock(IBClient.class);
    when(ibClient.getEClientSocket()).thenReturn(socket);
    when(ibClient.isConnected()).thenReturn(true);
    ContractService contracts = mock(ContractService.class);
    when(contracts.buildContract(anyString(), eq(Types.SecType.STK))).thenAnswer(inv -> {
      Contract contract = new Contract();
      contract.symbol(inv.getArgument(0));
      return contract;
    });
    config = new ApplicationProperties.MarketData();
    config.setMaxRequestsPerWindow(1000);
    service = new IbMarketDataService(ibClient, contracts, config, Clock.fixed(NOW, ZoneOffset.UTC), sleeps::add);
  }

  /** Answers every reqHistoricalData with {@code reply.accept(requestId, endDateTime)}. */
  private void onHistoricalRequest(BiConsumer<Integer, String> reply) {
    doAnswer(inv -> {
      reply.accept(inv.getArgument(0), inv.getArgument(2));
      return null;
    }).when(socket).reqHistoricalData(anyInt(), any(), anyString(), anyString(), anyString(), anyString(), anyInt(),
        anyInt(), anyBoolean(), any());
  }

  private static Bar bar(String time, double close) {
    return new Bar(time, close - 1, close + 1, close - 2, close, Decimal.get(1000), 10, Decimal.get(close));
  }

  private static String epoch(String instant) {
    return String.valueOf(Instant.parse(instant).getEpochSecond());
  }

  @Test
  void minuteHistoryIsFetchedOneDayPerRequestSkippingTheWeekend() {
    List<String> ends = new ArrayList<>();
    onHistoricalRequest((id, end) -> {
      ends.add(end);
      Instant endTime = Instant.parse(end.substring(0, 4) + "-" + end.substring(4, 6) + "-" + end.substring(6, 8)
          + "T" + end.substring(9) + "Z");
      service.onHistoricalData(id, bar(String.valueOf(endTime.minusSeconds(60).getEpochSecond()), 100));
      service.onHistoricalDataEnd(id);
    });

    // Friday 09:00 New York to Monday 09:00: Fri→Sat and Sun→Mon are asked for, Sat→Sun is not
    List<MarketBar> bars = service.historicalBars("AAPL", BarSize.MIN1,
        Instant.parse("2026-12-04T14:00:00Z"), Instant.parse("2026-12-07T14:00:00Z"));

    assertThat(ends).containsExactly("20261207-14:00:00", "20261205-14:00:00");
    assertThat(bars).extracting(MarketBar::time).containsExactly(
        Instant.parse("2026-12-05T13:59:00Z"), Instant.parse("2026-12-07T13:59:00Z"));
    verify(socket, times(2)).reqHistoricalData(anyInt(), any(), anyString(), eq("86400 S"), eq("1 min"),
        eq("TRADES"), eq(0), eq(2), eq(false), any());
  }

  @Test
  void dailyBarsStartAtNewYorkMidnightAndAreTrimmedToTheRange() {
    onHistoricalRequest((id, end) -> {
      service.onHistoricalData(id, bar("20261201", 10));
      service.onHistoricalData(id, bar("20261202", 11));
      service.onHistoricalData(id, bar("20261203", 12));
      service.onHistoricalDataEnd(id);
    });

    List<MarketBar> bars = service.historicalBars("AAPL", BarSize.DAY1,
        Instant.parse("2026-12-02T15:00:00Z"), Instant.parse("2026-12-03T12:00:00Z"));

    assertThat(bars).extracting(MarketBar::time).containsExactly(
        Instant.parse("2026-12-02T05:00:00Z"), Instant.parse("2026-12-03T05:00:00Z"));
    assertThat(bars.get(0).volume()).isEqualTo(1000);
  }

  @Test
  void unknownSymbolIs404AndNotTreatedAsAnOrderError() {
    onHistoricalRequest((id, end) ->
        assertThat(service.onError(id, 200, "No security definition has been found")).isTrue());

    assertThatThrownBy(() -> service.historicalBars("NOPE", BarSize.DAY1, NOW.minusSeconds(86400), NOW))
        .isInstanceOfSatisfying(MarketDataException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
  }

  @Test
  void noDataIsAnEmptyResultNotAnError() {
    onHistoricalRequest((id, end) -> service.onError(id, 162, "Historical Market Data Service error message:HMDS query returned no data"));

    assertThat(service.historicalBars("AAPL", BarSize.DAY1, NOW.minusSeconds(86400), NOW)).isEmpty();
  }

  @Test
  void pacingViolationIsRetriedAfterAPause() {
    int[] calls = {0};
    onHistoricalRequest((id, end) -> {
      if (calls[0]++ == 0) {
        service.onError(id, 162, "Historical Market Data Service error message:API historical data query pacing violation");
      } else {
        service.onHistoricalData(id, bar("20261204", 10));
        service.onHistoricalDataEnd(id);
      }
    });

    assertThat(service.historicalBars("AAPL", BarSize.DAY1, NOW.minusSeconds(5 * 86400), NOW)).hasSize(1);
    assertThat(sleeps).containsExactly(30_000L);
  }

  @Test
  void warningsDoNotFailTheRequest() {
    onHistoricalRequest((id, end) -> {
      service.onError(id, 2174, "Warning: time zone");
      service.onHistoricalData(id, bar("20261204", 10));
      service.onHistoricalDataEnd(id);
    });

    assertThat(service.historicalBars("AAPL", BarSize.DAY1, NOW.minusSeconds(5 * 86400), NOW)).hasSize(1);
  }

  @Test
  void tooWideAMinuteRangeIsRejectedBeforeCallingIb() {
    assertThatThrownBy(() -> service.historicalBars("AAPL", BarSize.MIN1, NOW.minusSeconds(11 * 86400), NOW))
        .isInstanceOf(IllegalArgumentException.class);
    verify(socket, never()).reqHistoricalData(anyInt(), any(), anyString(), anyString(), anyString(), anyString(),
        anyInt(), anyInt(), anyBoolean(), any());
  }

  @Test
  void disconnectedGatewayIs503() {
    when(ibClient.isConnected()).thenReturn(false);

    assertThatThrownBy(() -> service.latestPrices(List.of("AAPL")))
        .isInstanceOfSatisfying(MarketDataException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
  }

  @Test
  void errorsForOtherIdsAreLeftToTheOrderHandler() {
    assertThat(service.onError(12345, 201, "Order rejected")).isFalse();
  }

  /** Records what a stream reports. */
  private static final class Recorder implements IbMarketDataService.StreamListener {
    final List<MarketBar> bars = new ArrayList<>();
    int ready;
    final List<MarketDataException> failures = new ArrayList<>();

    @Override
    public void onBar(MarketBar bar) {
      bars.add(bar);
    }

    @Override
    public void onReady() {
      ready++;
    }

    @Override
    public void onFailure(MarketDataException failure) {
      failures.add(failure);
    }
  }

  @Test
  void aStreamAsksForKeepUpToDateAndPassesEveryBarOn() {
    Recorder recorder = new Recorder();
    int id = service.openStream("AAPL", BarSize.MIN1, recorder);

    verify(socket).reqHistoricalData(eq(id), any(), eq(""), eq("1 D"), eq("1 min"), eq("TRADES"), eq(0), eq(2),
        eq(true), any());
    service.onHistoricalData(id, bar(epoch("2026-12-07T14:59:00Z"), 100));
    service.onHistoricalDataEnd(id);
    service.onHistoricalDataUpdate(id, bar(epoch("2026-12-07T15:00:00Z"), 101));

    assertThat(recorder.bars).extracting(MarketBar::close).containsExactly(100.0, 101.0);
    assertThat(recorder.ready).isEqualTo(1);
  }

  @Test
  void aStreamErrorIsReportedOnceAndNotTreatedAsAnOrderError() {
    Recorder recorder = new Recorder();
    int id = service.openStream("AAPL", BarSize.MIN1, recorder);

    assertThat(service.onError(id, 162, "Historical Market Data Service error message:API scanner subscription"))
        .isTrue();
    service.onHistoricalDataUpdate(id, bar(epoch("2026-12-07T15:00:00Z"), 101));

    assertThat(recorder.failures).hasSize(1);
    assertThat(recorder.bars).isEmpty();
    assertThat(service.onError(id, 162, "late")).isFalse(); // no longer ours: it failed, it was not cancelled
  }

  @Test
  void aLostConnectionFailsEveryStream() {
    Recorder first = new Recorder();
    Recorder second = new Recorder();
    service.openStream("AAPL", BarSize.MIN1, first);
    service.openStream("MSFT", BarSize.DAY1, second);

    service.onConnectionLost("test");

    assertThat(first.failures).hasSize(1);
    assertThat(second.failures).hasSize(1);
    assertThat(first.failures.get(0).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }

  @Test
  void aCancelledStreamIsStoppedAtIbAndItsLateAnswersIgnored() {
    Recorder recorder = new Recorder();
    int id = service.openStream("AAPL", BarSize.MIN1, recorder);

    service.cancelStream(id);
    service.onHistoricalDataUpdate(id, bar(epoch("2026-12-07T15:00:00Z"), 101));

    verify(socket).cancelHistoricalData(id);
    assertThat(recorder.bars).isEmpty();
    assertThat(service.onError(id, 366, "No historical data query found")).isTrue(); // retired, not an order's
  }

  @Test
  void aStreamCannotOpenWhileDisconnected() {
    when(ibClient.isConnected()).thenReturn(false);

    assertThatThrownBy(() -> service.openStream("AAPL", BarSize.MIN1, new Recorder()))
        .isInstanceOf(MarketDataException.class);
    verify(socket, never()).reqHistoricalData(anyInt(), any(), anyString(), anyString(), anyString(), anyString(),
        anyInt(), anyInt(), anyBoolean(), any());
  }

  @Test
  void latestPricePrefersTheLastTradeAndFallsBackToTheClose() {
    doAnswer(inv -> {
      int id = inv.getArgument(0);
      Contract contract = inv.getArgument(1);
      if (contract.symbol().equals("AAPL")) {
        service.onTickPrice(id, TickType.CLOSE.index(), 199.0);
        service.onTickPrice(id, TickType.LAST.index(), 201.5);
      } else if (contract.symbol().equals("MSFT")) {
        service.onTickPrice(id, TickType.CLOSE.index(), 410.0);
        service.onTickSnapshotEnd(id);
      } else {
        service.onError(id, 200, "No security definition has been found");
      }
      return null;
    }).when(socket).reqMktData(anyInt(), any(), anyString(), anyBoolean(), anyBoolean(), any());

    Map<String, Double> prices = service.latestPrices(List.of("AAPL", "MSFT", "NOPE"));

    assertThat(prices).containsExactly(Map.entry("AAPL", 201.5), Map.entry("MSFT", 410.0));
    verify(socket).reqMarketDataType(1);
    verify(socket, times(3)).reqMktData(anyInt(), any(), eq(""), eq(true), eq(false), any());
  }

  @Test
  void ibDurationsAndBarTimes() {
    assertThat(IbMarketDataService.dailyDuration(NOW.minusSeconds(30 * 86400), NOW)).isEqualTo("31 D");
    assertThat(IbMarketDataService.dailyDuration(NOW.minusSeconds(800 * 86400L), NOW)).isEqualTo("3 Y");
    assertThat(IbMarketDataService.parseBarTime("20260701")).isEqualTo(Instant.parse("2026-07-01T04:00:00Z"));
    assertThat(IbMarketDataService.parseBarTime("1765000000")).isEqualTo(Instant.ofEpochSecond(1765000000));
  }
}
