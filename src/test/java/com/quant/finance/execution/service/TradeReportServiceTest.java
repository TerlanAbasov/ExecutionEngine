package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.ContractDetails;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.config.ExecutionParam;
import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.marketdata.MarketHoursService;
import com.quant.finance.execution.marketdata.TradingHours;
import com.quant.finance.execution.model.ClosedTrade;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.ExecutionRepository;
import com.quant.finance.execution.repository.OrderRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TradeReportServiceTest {

  private static final ZoneId BAKU = ZoneId.of("Asia/Baku");
  private static final LocalDate WEDNESDAY = LocalDate.of(2026, 12, 30);

  private final ExecutionRepository executions = mock(ExecutionRepository.class);
  private final OrderRepository orders = mock(OrderRepository.class);
  private final PositionService positions = mock(PositionService.class);
  private final AccountService account = mock(AccountService.class);
  private final MarketHoursService marketHours = mock(MarketHoursService.class);
  private final NotificationService notifications = mock(NotificationService.class);
  private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
  private final List<ExecutionEntity> fills = new ArrayList<>();
  private TradeReportService service;

  private static Instant ny(LocalDate day, int hour, int minute) {
    return day.atTime(hour, minute).atZone(TradingHours.NEW_YORK).toInstant();
  }

  private static LocalDateTime baku(LocalDate day, int nyHour, int nyMinute) {
    return LocalDateTime.ofInstant(ny(day, nyHour, nyMinute), BAKU);
  }

  private static TradingHours hours() {
    ContractDetails details = new ContractDetails();
    details.timeZoneId("US/Eastern");
    details.liquidHours("20261230:0930-20261230:1600;20261231:0930-20261231:1300;20270101:CLOSED");
    details.tradingHours("20261230:0400-20261230:2000;20261231:0400-20261231:1700;20270101:CLOSED");
    return TradingHours.of(details);
  }

  private TradeReportService service(Instant started, Map<ExecutionParam, String> params) {
    when(marketHours.now()).thenReturn(started);
    return new TradeReportService(executions, orders, positions, account, marketHours, notifications,
        TestParams.with(params), BAKU, scheduler);
  }

  @BeforeEach
  void setUp() {
    when(marketHours.hoursIfKnown(eq("SPY"), any())).thenReturn(Optional.of(hours()));
    when(executions.findBySymbolSince(eq("TQQQ"), any())).thenReturn(fills);
    when(executions.symbolsFilledSince(any())).thenReturn(List.of("TQQQ"));
    when(account.getSummary()).thenReturn(Map.of("NetLiquidation",
        new AccountService.AccountValue("1000000", "USD", Instant.EPOCH)));
    service = service(ny(WEDNESDAY, 9, 0), Map.of());
  }

  private OrderEntity order(int id, Types.Action action) {
    OrderEntity order = OrderEntity.builder().brokerOrderId(id).symbol("TQQQ").action(action)
        .orderType(OrderType.MKT).createdBy("decision-engine").build();
    when(orders.findByBrokerOrderId(id)).thenReturn(Optional.of(order));
    return order;
  }

  private void fill(OrderEntity order, String price, String commission, LocalDateTime at) {
    fills.add(ExecutionEntity.builder().execId("e" + fills.size()).order(order).filledQuantity(195d)
        .price(new BigDecimal(price)).commission(commission == null ? null : new BigDecimal(commission))
        .createdAt(at).build());
  }

  @Test
  void aFillThatLeavesTheSymbolFlatIsReportedOnce() {
    fill(order(1, Types.Action.SELL), "52.06", "1.05", baku(WEDNESDAY, 10, 0));
    fill(order(2, Types.Action.BUY), "49.91", "1.05", baku(WEDNESDAY, 11, 30));
    when(marketHours.now()).thenReturn(ny(WEDNESDAY, 11, 31));

    service.checkClosed(2, 1);
    service.checkClosed(2, 1);

    verify(notifications, times(1)).notify("""
        ✅ TQQQ closed · short 195 · +4.11%
        Entry 52.06 → exit 49.91 · strategy exit
        P&L +$417.15 after $2.10 commission
        Held 1h 30m""");
  }

  @Test
  void itWaitsWhileThePositionIsOpenOrTheCommissionIsMissingAndAnEntryIsNeverReported() {
    fill(order(1, Types.Action.SELL), "52.06", "1.05", baku(WEDNESDAY, 10, 0));
    fill(order(2, Types.Action.BUY), "49.91", null, baku(WEDNESDAY, 11, 30));
    when(marketHours.now()).thenReturn(ny(WEDNESDAY, 11, 31));
    when(positions.getPositionBySymbol("TQQQ")).thenReturn(Position.builder().symbol("TQQQ").quantity(-195d).build());

    service.checkClosed(2, 1);
    when(positions.getPositionBySymbol("TQQQ")).thenReturn(null);
    service.checkClosed(2, 2);
    service.checkClosed(1, 1); // the entry's own fill, seen while flat: not the closing order

    verify(scheduler, times(2)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS));
    verify(notifications, never()).notify(anyString());

    service.checkClosed(2, TradeReportService.MAX_CHECKS);
    verify(notifications).notify(org.mockito.ArgumentMatchers.contains("after $1.05 commission (IB hasn't"));
  }

  @Test
  void theDayReportGoesOutOnceAfterTheCloseWithTheDaysTrades() {
    fill(order(1, Types.Action.SELL), "52.06", "1.05", baku(WEDNESDAY.minusDays(1), 10, 0));
    fill(order(2, Types.Action.BUY), "49.91", "1.05", baku(WEDNESDAY, 11, 30));
    when(positions.getAll()).thenReturn(List.of(Position.builder().symbol("SNDK").quantity(-118d)
        .unrealizedPnl(-12.4).build()));

    service.dayReportIfDue(ny(WEDNESDAY, 16, 9));
    verify(notifications, never()).notify(anyString());

    service.dayReportIfDue(ny(WEDNESDAY, 16, 10));
    service.dayReportIfDue(ny(WEDNESDAY, 16, 20));

    verify(notifications, times(1)).notify("""
        📈 Day report · Wed 30 Dec 2026
        Closed trades: 1 (1 win, 0 losses) · P&L +$417.15 after $2.10 commission
        ✅ TQQQ short 195 · +4.11% · +$417.15 · strategy exit
        Still open: SNDK short 118 (unrealized −$12.40)
        Net liquidation $1,000,000.00 · today's closed P&L is +0.04% of it""");
  }

  @Test
  void aHalfDaysReportFollowsItsEarlyCloseAndARestartAfterTheTimeDoesNotResend() {
    LocalDate halfDay = WEDNESDAY.plusDays(1);
    service = service(ny(halfDay, 9, 0), Map.of(ExecutionParam.DAILY_REPORT_AFTER_CLOSE, "5m"));
    service.dayReportIfDue(ny(halfDay, 13, 5));
    verify(notifications).notify(org.mockito.ArgumentMatchers.startsWith("📈 Day report · Thu 31 Dec 2026\nNo trades"));

    TradeReportService restarted = service(ny(halfDay, 13, 30), Map.of());
    restarted.dayReportIfDue(ny(halfDay, 13, 31));
    verify(notifications, times(1)).notify(anyString());
  }

  @Test
  void switchedOffNothingIsSent() {
    service = service(ny(WEDNESDAY, 9, 0), Map.of(ExecutionParam.TELEGRAM_TRADE_REPORTS, "false"));
    service.onFilled(new OrderFilledEvent(2));
    service.dayReportIfDue(ny(WEDNESDAY, 16, 10));
    verify(scheduler, never()).schedule(any(Runnable.class), anyLong(), any());
    verify(notifications, never()).notify(anyString());
  }

  @Test
  void onRequestWhileTheMarketIsOpenItIsTheDaySoFar() {
    fill(order(1, Types.Action.SELL), "52.06", "1.05", baku(WEDNESDAY, 10, 0));
    fill(order(2, Types.Action.BUY), "49.91", "1.05", baku(WEDNESDAY, 11, 30));
    when(positions.getAll()).thenReturn(List.of());
    when(marketHours.now()).thenReturn(ny(WEDNESDAY, 11, 42));

    assertThat(service.summaryNow()).startsWith("""
        📊 Day so far · Wed 30 Dec 2026 · 11:42 ET (market open until 16:00 ET)
        Closed trades: 1 (1 win, 0 losses) · P&L +$417.15""");
  }

  @Test
  void onRequestAfterTheCloseOrBeforeTheOpenItIsTheLastTradingDayInFull() {
    fill(order(1, Types.Action.SELL), "52.06", "1.05", baku(WEDNESDAY, 10, 0));
    fill(order(2, Types.Action.BUY), "49.91", "1.05", baku(WEDNESDAY, 11, 30));
    when(positions.getAll()).thenReturn(List.of());

    when(marketHours.now()).thenReturn(ny(WEDNESDAY, 18, 0));
    assertThat(service.summaryNow()).startsWith("📈 Day report · Wed 30 Dec 2026 (full day)\nClosed trades: 1");

    // New Year's Day (closed): Thursday's half day is the last one
    when(marketHours.now()).thenReturn(ny(WEDNESDAY.plusDays(2), 10, 0));
    assertThat(service.summaryNow()).startsWith("📈 Day report · Thu 31 Dec 2026 (full day)\nNo trades closed");

    // IB's calendar starts at today: the last day a trade closed
    when(marketHours.hoursIfKnown(eq("SPY"), any())).thenReturn(Optional.empty());
    when(marketHours.now()).thenReturn(ny(WEDNESDAY.plusDays(1), 8, 0));
    assertThat(service.summaryNow()).startsWith("📈 Day report · Wed 30 Dec 2026 (full day)");
  }

  @Test
  void numbersAreWrittenForReading() {
    assertThat(TradeReportService.money(new BigDecimal("-1234.5"))).isEqualTo("−$1,234.50");
    assertThat(TradeReportService.percent(new BigDecimal("-0.6449"))).isEqualTo("−0.64%");
    assertThat(TradeReportService.percent(new BigDecimal("-0.0021"))).isEqualTo("−0.00%");
    assertThat(TradeReportService.percent(new BigDecimal("0.0021"))).isEqualTo("+0.00%");
    assertThat(TradeReportService.dayMessage(WEDNESDAY, List.<ClosedTrade>of(), List.of(
        Position.builder().symbol("ETH").quantity(0.00004158).securityType("CRYPTO").unrealizedPnl(-0.02).build(),
        Position.builder().symbol("SNDK").quantity(-118d).securityType("STK").build()), null))
        .endsWith("Still open: SNDK short 118");
    assertThat(TradeReportService.price(new BigDecimal("7.765003"))).isEqualTo("7.765");
    assertThat(TradeReportService.held(Duration.ofSeconds(40))).isEqualTo("40s");
    assertThat(TradeReportService.held(Duration.ofMinutes(60 * 27 + 12))).isEqualTo("1d 3h 12m");
    assertThat(TradeReportService.dayMessage(WEDNESDAY, List.<ClosedTrade>of(), List.of(), null))
        .isEqualTo("📈 Day report · Wed 30 Dec 2026\nNo trades closed\nNo open positions");
  }
}
