package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.Decimal;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import com.quant.finance.execution.repository.OrderRepository;
import io.micrometer.tracing.Tracer;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

class OrderServiceProtectionTest {

  private OrderRepository repository;
  private NotificationService notifications;
  private IBClient ib;
  private OrderService service;

  @BeforeEach
  void setUp() {
    repository = mock(OrderRepository.class);
    notifications = mock(NotificationService.class);
    ib = mock(IBClient.class);
    service = new OrderService(repository, notifications, mock(PositionService.class), mock(Tracer.class),
        mock(ApplicationEventPublisher.class));
    ReflectionTestUtils.setField(service, "ibClient", ib);
    ReflectionTestUtils.setField(service, "cryptoTradeExecutor", mock(CryptoTradeExecutor.class));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  private static OrderEntity order(int id, Integer parentId, OrderType type, OrderStatus status) {
    return OrderEntity.builder()
        .brokerOrderId(id)
        .parentOrderId(parentId)
        .symbol("AAPL")
        .action(Types.Action.SELL)
        .orderType(type)
        .quantity(10d)
        .status(status)
        .build();
  }

  @Test
  void onlyTheProtectiveChildrenAreCancelledBeforeAnExit() {
    when(repository.findBySymbolAndStatusIn(eq("AAPL"), anyList())).thenReturn(List.of(
        order(100, null, OrderType.LMT, OrderStatus.Submitted), // a working entry, not a protective order
        order(101, 99, OrderType.LMT, OrderStatus.PreSubmitted),
        order(102, 99, OrderType.TRAIL, OrderStatus.PreSubmitted)));

    int cancelled = service.cancelProtectiveOrders("AAPL");

    assertThat(cancelled).isEqualTo(2);
    verify(ib).cancelOrder(eq(101), any());
    verify(ib).cancelOrder(eq(102), any());
    verify(ib, never()).cancelOrder(eq(100), any());
  }

  @Test
  void aProtectiveFillIsAnnouncedOnceThoughIbRepeatsFilled() {
    OrderEntity stop = order(102, 99, OrderType.TRAIL, OrderStatus.PreSubmitted);
    stop.setTrailingPercent(new BigDecimal("1.00"));
    when(repository.findByBrokerOrderId(102)).thenReturn(Optional.of(stop));

    service.orderStatus(102, "Filled", Decimal.get(10), Decimal.ZERO, 103.95, 0, 0, 0, 0, "", 0);
    service.orderStatus(102, "Filled", Decimal.get(10), Decimal.ZERO, 103.95, 0, 0, 0, 0, "", 0);

    verify(notifications, times(1)).notify(contains("Trailing stop filled"));
    verify(notifications, times(1)).notify(contains("trail 1%"));
  }

  @Test
  void anEntryFillIsNotAnnouncedAsAProtectiveFill() {
    when(repository.findByBrokerOrderId(100)).thenReturn(Optional.of(order(100, null, OrderType.MKT,
        OrderStatus.Submitted)));

    service.orderStatus(100, "Filled", Decimal.get(10), Decimal.ZERO, 100.0, 0, 0, 0, 0, "", 0);

    verify(notifications, never()).notify(contains("stop filled"));
    verify(notifications, never()).notify(contains("Take profit filled"));
  }

  @Test
  void aFilledEntryOrExitGetsOneLineAndOnePositionRequestThoughIbRepeatsFilled() {
    PositionService positionService = mock(PositionService.class);
    service = new OrderService(repository, notifications, positionService, mock(Tracer.class),
        mock(ApplicationEventPublisher.class));
    ReflectionTestUtils.setField(service, "ibClient", ib);
    ReflectionTestUtils.setField(service, "cryptoTradeExecutor", mock(CryptoTradeExecutor.class));
    OrderEntity exit = order(300, null, OrderType.MKT, OrderStatus.Submitted);
    when(repository.findByBrokerOrderId(300)).thenReturn(Optional.of(exit));

    for (int i = 0; i < 3; i++) {
      service.orderStatus(300, "Filled", Decimal.get(10), Decimal.ZERO, 7.71, 0, 0, 0, 0, "", 0);
    }

    verify(notifications, times(1)).notify(org.mockito.ArgumentMatchers.anyString());
    verify(notifications).notify("📤 Exit filled: SELL 10 AAPL at 7.71, order 300");
    verify(positionService, times(1)).syncronizePositions();
  }

  @Test
  void theReportedTrailingStopIsSavedOnlyWhenItMoves() {
    OrderEntity stop = order(102, 99, OrderType.TRAIL, OrderStatus.PreSubmitted);
    when(repository.findByBrokerOrderId(102)).thenReturn(Optional.of(stop));

    service.recordReportedStop(102, 103.95);
    service.recordReportedStop(102, 103.95);
    service.recordReportedStop(102, Double.MAX_VALUE);

    assertThat(stop.getReportedStopPrice()).isEqualByComparingTo("103.95");
    verify(repository, times(1)).save(stop);
  }

  @Test
  void appliedProtectionShowsWhatReallyProtectsTheEntry() {
    OrderEntity entry = order(100, null, OrderType.MKT, OrderStatus.ApiPending);
    entry.setTakeProfitMode(TakeProfitMode.NONE);
    entry.setTakeProfitPrice(new BigDecimal("110"));
    entry.setStopLossPrice(new BigDecimal("99"));
    List<ProtectiveOrders.Child> plan = ProtectiveOrders.plan(
        new ProtectiveOrders.Settings(StopMode.TRAILING, new BigDecimal("1"), null, null, TakeProfitMode.NONE,
            new BigDecimal("10"), null),
        Types.Action.BUY, new BigDecimal("100"), new BigDecimal("110"), new BigDecimal("99"));

    service.applyProtection(entry, plan);

    assertThat(entry.getTakeProfitPrice()).isNull();
    assertThat(entry.getStopLossPrice()).isEqualByComparingTo("99.00"); // trail start estimate
  }

  @Test
  void aChildRecordsWhatWasSent() {
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    OrderEntity entry = order(100, null, OrderType.MKT, OrderStatus.ApiPending);
    entry.setAction(Types.Action.BUY);
    entry.setStopMode(StopMode.FIXED_THEN_TRAIL);
    entry.setTakeProfitMode(TakeProfitMode.NONE);
    entry.setStrategy(StrategyEntity.builder().name("kalman").build());
    ProtectiveOrders.Child stop = new ProtectiveOrders.Child(ProtectiveOrders.Role.STOP, OrderType.STP, null,
        new BigDecimal("99"), null,
        new ProtectiveOrders.Adjustment(new BigDecimal("103"), new BigDecimal("101.97"), new BigDecimal("1")),
        new BigDecimal("99"));

    try (var ids = org.mockito.Mockito.mockStatic(IBClient.class)) {
      ids.when(IBClient::getNextOrderId).thenReturn(201);
      ArgumentCaptor<OrderEntity> saved = ArgumentCaptor.forClass(OrderEntity.class);

      service.buildAndSaveChildOrder(entry, stop, Types.Action.SELL);

      verify(repository).save(saved.capture());
      OrderEntity child = saved.getValue();
      assertThat(child.getBrokerOrderId()).isEqualTo(201);
      assertThat(child.getParentOrderId()).isEqualTo(100);
      assertThat(child.getStopMode()).isEqualTo(StopMode.FIXED_THEN_TRAIL);
      assertThat(child.getStopLossPrice()).isEqualByComparingTo("99");
      assertThat(child.getTriggerPrice()).isEqualByComparingTo("103");
      assertThat(child.getAdjustedStopPrice()).isEqualByComparingTo("101.97");
      assertThat(child.getAdjustedTrailingPercent()).isEqualByComparingTo("1");
      assertThat(child.getTakeProfitPrice()).isNull();
    }
    verify(ib, never()).cancelOrder(anyInt(), any());
  }

  @Test
  void anExitCancelsOnlyTheProtectionOfEntriesSentBeforeIt() {
    when(repository.findBySymbolAndStatusIn(eq("AAPL"), anyList())).thenReturn(List.of(
        order(101, 99, OrderType.LMT, OrderStatus.PreSubmitted),
        order(402, 400, OrderType.STP, OrderStatus.PreSubmitted))); // the stop of an entry sent after the exit

    int cancelled = service.cancelProtectiveOrdersOlderThan("AAPL", 300);

    assertThat(cancelled).isEqualTo(1);
    verify(ib).cancelOrder(eq(101), any());
    verify(ib, never()).cancelOrder(eq(402), any());
  }

  @Test
  void aFilledProtectiveOrderCancelsOnlyTheExitsSentAfterItsEntry() {
    OrderEntity laterExit = order(300, null, OrderType.LMT, OrderStatus.Submitted);
    OrderEntity olderExit = order(50, null, OrderType.LMT, OrderStatus.Submitted);
    OrderEntity newEntry = order(310, null, OrderType.MKT, OrderStatus.Submitted);
    newEntry.setStopMode(StopMode.FIXED);
    when(repository.findBySymbolAndStatusIn(eq("AAPL"), anyList()))
        .thenReturn(List.of(laterExit, olderExit, newEntry, order(102, 100, OrderType.STP, OrderStatus.Filled)));

    int cancelled = service.cancelWorkingExits("AAPL", 100);

    assertThat(cancelled).isEqualTo(1);
    verify(ib).cancelOrder(eq(300), any());
    verify(ib, times(1)).cancelOrder(anyInt(), any());
  }

  @Test
  void theFirstFilledStatusIsPublishedOnceAsAFill() {
    ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    service = new OrderService(repository, notifications, mock(PositionService.class), mock(Tracer.class), events);
    ReflectionTestUtils.setField(service, "ibClient", ib);
    ReflectionTestUtils.setField(service, "cryptoTradeExecutor", mock(CryptoTradeExecutor.class));
    OrderEntity exit = order(300, null, OrderType.LMT, OrderStatus.Submitted);
    when(repository.findByBrokerOrderId(300)).thenReturn(Optional.of(exit));

    service.orderStatus(300, "Filled", Decimal.get(10), Decimal.get(0), 86.44, 0, 0, 0, 0, "", 0);
    service.orderStatus(300, "Filled", Decimal.get(10), Decimal.get(0), 86.44, 0, 0, 0, 0, "", 0);

    verify(events, times(1)).publishEvent(new OrderFilledEvent(300));
  }

  @Test
  void anOrderDescribesItsRoleForTheLogs() {
    OrderEntity stop = order(102, 100, OrderType.STP, OrderStatus.Submitted);
    stop.setStopLossPrice(new BigDecimal("77.37"));
    OrderEntity exit = order(300, null, OrderType.LMT, OrderStatus.Submitted);
    exit.setLimitPrice(new BigDecimal("86.44"));

    assertThat(OrderService.describe(stop)).isEqualTo("STOP of 100 SELL 10 AAPL STP 77.37");
    assertThat(OrderService.describe(exit)).isEqualTo("EXIT SELL 10 AAPL LMT 86.44");
  }

  @Test
  void aNewSignalCancelsOnlyTheStrategysUnfilledEntriesForTheSymbol() {
    var kalman = com.quant.finance.execution.entity.StrategyEntity.builder().id(3).name("kalman_trend").build();
    var other = com.quant.finance.execution.entity.StrategyEntity.builder().id(4).name("kama_trend").build();
    OrderEntity stale = OrderEntity.builder().brokerOrderId(1011363615).symbol("AAPL").action(Types.Action.BUY)
        .orderType(OrderType.MKT).quantity(186d).status(OrderStatus.PreSubmitted).stopMode(StopMode.FIXED)
        .strategy(kalman).build();
    OrderEntity otherStrategys = OrderEntity.builder().brokerOrderId(2).symbol("AAPL").action(Types.Action.BUY)
        .orderType(OrderType.MKT).quantity(5d).status(OrderStatus.PreSubmitted).stopMode(StopMode.FIXED)
        .strategy(other).build();
    OrderEntity itsStop = OrderEntity.builder().brokerOrderId(1011363617).parentOrderId(1011363615).symbol("AAPL")
        .action(Types.Action.SELL).orderType(OrderType.STP).quantity(186d).status(OrderStatus.PreSubmitted)
        .strategy(kalman).build();
    when(repository.findBySymbolAndStatusIn(eq("AAPL"), anyList())).thenReturn(List.of(stale, otherStrategys, itsStop));

    int cancelled = service.cancelUnfilledEntries("AAPL", kalman);

    assertThat(cancelled).isEqualTo(1);
    verify(ib).cancelOrder(eq(1011363615), any());
    verify(ib, never()).cancelOrder(eq(2), any());
    verify(ib, never()).cancelOrder(eq(1011363617), any()); // IB cancels the children with their entry
  }

  @Test
  void aFilledTakeProfitCancelsTheBackupStopOfItsEntryOnly() {
    OrderEntity backupStop = OrderEntity.builder().brokerOrderId(1011363675).parentOrderId(1011363672).symbol("AAPL")
        .action(Types.Action.BUY).orderType(OrderType.STP).quantity(185d).status(OrderStatus.PreSubmitted).build();
    OrderEntity otherEntrysStop = OrderEntity.builder().brokerOrderId(1011363700).parentOrderId(1011363699)
        .symbol("AAPL").action(Types.Action.BUY).orderType(OrderType.STP).quantity(10d)
        .status(OrderStatus.PreSubmitted).build();
    when(repository.findBySymbolAndStatusIn(eq("AAPL"), anyList())).thenReturn(List.of(backupStop, otherEntrysStop));

    int cancelled = service.cancelOtherProtectiveOrders("AAPL", 1011363672, 1011363673);

    assertThat(cancelled).isEqualTo(1);
    verify(ib).cancelOrder(eq(1011363675), any());
    verify(ib, never()).cancelOrder(eq(1011363700), any());
  }
}
