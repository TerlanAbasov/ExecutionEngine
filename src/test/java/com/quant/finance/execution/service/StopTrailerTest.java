package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.Contract;
import com.ib.client.Order;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.marketdata.LiveBarFeed;
import com.quant.finance.execution.model.Position;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class StopTrailerTest {

  private OrderService orders;
  private LiveBarFeed feed;
  private NotificationService notifications;
  private IBClient ib;
  private PositionService positions;
  private StopTrailer trailer;
  private final List<OrderEntity> table = new ArrayList<>();

  /** A long's fixed stop at 99 that trails 1% from 101.97 once the price reaches 103 (entry 100 filled). */
  private final OrderEntity stop = OrderEntity.builder().brokerOrderId(102).parentOrderId(100).symbol("TQQQ")
      .action(Types.Action.SELL).orderType(OrderType.STP).quantity(186d).status(OrderStatus.PreSubmitted)
      .stopLossPrice(new BigDecimal("99")).triggerPrice(new BigDecimal("103"))
      .adjustedStopPrice(new BigDecimal("101.97")).adjustedTrailingPercent(new BigDecimal("1")).build();

  @BeforeEach
  void setUp() {
    orders = mock(OrderService.class);
    feed = mock(LiveBarFeed.class);
    notifications = mock(NotificationService.class);
    ib = mock(IBClient.class);
    when(ib.isConnected()).thenReturn(true);
    positions = mock(PositionService.class);
    trailer = new StopTrailer(orders, feed, notifications, positions);
    ReflectionTestUtils.setField(trailer, "ibClient", ib);
    table.add(stop);
    when(orders.findStopsToTrail()).thenReturn(List.of(stop));
    when(orders.findBySymbol("TQQQ")).thenReturn(table);
    when(orders.findByBrokerOrderId(100)).thenReturn(Optional.of(
        OrderEntity.builder().brokerOrderId(100).status(OrderStatus.Filled).build()));
    when(orders.buildAndSaveTrailingStop(any())).thenAnswer(call -> {
      OrderEntity fixed = call.getArgument(0);
      OrderEntity trail = OrderEntity.builder().brokerOrderId(200).parentOrderId(fixed.getParentOrderId())
          .symbol(fixed.getSymbol()).action(fixed.getAction()).orderType(OrderType.TRAIL)
          .quantity(fixed.getQuantity()).status(OrderStatus.ApiPending).stopLossPrice(fixed.getAdjustedStopPrice())
          .trailingPercent(fixed.getAdjustedTrailingPercent()).createdBy(StopTrailer.PLACER).build();
      table.add(trail);
      return trail;
    });
  }

  private void price(double last) {
    when(feed.latestPrices(any())).thenReturn(Map.of("TQQQ", last));
  }

  @Test
  void belowTheTriggerNothingChanges() {
    price(102.9);

    trailer.run();

    verify(ib, never()).placeOrder(any(), any());
  }

  @Test
  void atTheTriggerATrailingStopGoesOutAndTheFixedOneStaysUntilIbAcceptsIt() {
    price(103.2);

    trailer.run();

    ArgumentCaptor<Order> sent = ArgumentCaptor.forClass(Order.class);
    verify(ib).placeOrder(any(Contract.class), sent.capture());
    Order trail = sent.getValue();
    assertThat(trail.orderType()).isEqualTo(OrderType.TRAIL);
    assertThat(trail.action()).isEqualTo(Types.Action.SELL);
    assertThat(trail.trailingPercent()).isEqualTo(1.0);
    assertThat(trail.trailStopPrice()).isEqualTo(101.97);
    assertThat(trail.tif()).isEqualTo(Types.TimeInForce.GTC);
    assertThat(trail.totalQuantity().longValue()).isEqualTo(186);
    verify(orders, never()).cancelIfWorking(any());

    trailer.run(); // not confirmed yet: no second trail, no cancel
    verify(ib, times(1)).placeOrder(any(), any());
    verify(orders, never()).cancelIfWorking(any());

    table.get(1).setStatus(OrderStatus.PreSubmitted);
    trailer.run();
    verify(orders).cancelIfWorking(stop);
    verify(ib, times(1)).placeOrder(any(), any());
  }

  @Test
  void aShortsStopTrailsWhenThePriceFallsToTheTrigger() {
    stop.setAction(Types.Action.BUY);
    stop.setTriggerPrice(new BigDecimal("48.11"));
    price(48.30);
    trailer.run();
    verify(ib, never()).placeOrder(any(), any());

    price(48.05);
    trailer.run();
    verify(ib).placeOrder(any(), any());
  }

  @Test
  void beforeTheEntryFillsNothingIsSent() {
    when(orders.findByBrokerOrderId(100)).thenReturn(Optional.of(
        OrderEntity.builder().brokerOrderId(100).status(OrderStatus.PreSubmitted).build()));
    price(110);

    trailer.run();

    verify(ib, never()).placeOrder(any(), any());
  }

  @Test
  void aRejectedTrailLeavesTheFixedStopAndIsReportedOnceNotRetried() {
    price(103.2);
    trailer.run();
    table.get(1).setStatus(OrderStatus.Inactive);

    trailer.run();
    trailer.run();

    verify(orders, never()).cancelIfWorking(any());
    verify(ib, times(1)).placeOrder(any(), any());
    verify(notifications, times(1)).notify(org.mockito.ArgumentMatchers.contains("fixed stop 102 at 99 stays"));
  }

  @Test
  void withoutIbNothingIsChecked() {
    when(ib.isConnected()).thenReturn(false);

    trailer.run();

    verify(orders, never()).findStopsToTrail();
    verify(notifications, never()).notify(anyString());
  }

  /**
   * The trail took over: trailing stop 200 works, IB cancelled fixed stop 102 and take-profit 101 (SELL 186 at 110)
   * together, {@code tpCancelledAfter} after the stop.
   */
  private OrderEntity trailTookOver(java.time.Duration tpCancelledAfter, double held) {
    LocalDateTime stopGone = LocalDateTime.of(2026, 12, 31, 19, 41, 30);
    stop.setStatus(OrderStatus.Cancelled);
    stop.setUpdatedAt(stopGone);
    OrderEntity takeProfit = OrderEntity.builder().brokerOrderId(101).parentOrderId(100).symbol("TQQQ")
        .action(Types.Action.SELL).orderType(OrderType.LMT).quantity(186d).status(OrderStatus.Cancelled)
        .takeProfitPrice(new BigDecimal("110")).updatedAt(stopGone.plus(tpCancelledAfter)).build();
    OrderEntity trail = OrderEntity.builder().brokerOrderId(200).parentOrderId(100).symbol("TQQQ")
        .action(Types.Action.SELL).orderType(OrderType.TRAIL).quantity(186d).status(OrderStatus.PreSubmitted)
        .createdBy(StopTrailer.PLACER).build();
    table.add(takeProfit);
    table.add(trail);
    when(orders.findStopsToTrail()).thenReturn(List.of());
    when(orders.findCancellableOrders()).thenReturn(List.of(trail));
    when(positions.getPositionBySymbol("TQQQ"))
        .thenReturn(Position.builder().symbol("TQQQ").quantity(held).build());
    when(orders.buildAndSaveRestoredTakeProfit(any(), any())).thenAnswer(call -> {
      OrderEntity original = call.getArgument(0);
      OrderEntity restored = OrderEntity.builder().brokerOrderId(300).parentOrderId(100).symbol("TQQQ")
          .action(original.getAction()).orderType(OrderType.LMT).quantity(186d).status(OrderStatus.ApiPending)
          .takeProfitPrice(original.getTakeProfitPrice()).createdBy(StopTrailer.PLACER).build();
      table.add(restored);
      return restored;
    });
    return takeProfit;
  }

  @Test
  void theTakeProfitIbCancelledWithTheFixedStopIsSentAgainOnce() {
    OrderEntity takeProfit = trailTookOver(java.time.Duration.ZERO, 186);

    trailer.run();
    trailer.run();

    ArgumentCaptor<Order> sent = ArgumentCaptor.forClass(Order.class);
    verify(ib, times(1)).placeOrder(any(Contract.class), sent.capture());
    Order target = sent.getValue();
    assertThat(target.orderType()).isEqualTo(OrderType.LMT);
    assertThat(target.action()).isEqualTo(Types.Action.SELL);
    assertThat(target.lmtPrice()).isEqualTo(110.0);
    assertThat(target.totalQuantity().longValue()).isEqualTo(186);
    assertThat(target.tif()).isEqualTo(Types.TimeInForce.GTC);
    assertThat(target.parentId()).isZero();
    assertThat(target.ocaGroup()).isNullOrEmpty();
    verify(orders).buildAndSaveRestoredTakeProfit(takeProfit, table.get(2));
    verify(notifications).notify(org.mockito.ArgumentMatchers.contains("take-profit 300 re-sent at 110"));
  }

  @Test
  void aTakeProfitCancelledLaterByAnExitIsNotSentAgain() {
    trailTookOver(java.time.Duration.ofHours(2), 186);

    trailer.run();

    verify(ib, never()).placeOrder(any(), any());
  }

  @Test
  void noTakeProfitIsSentOnceThePositionIsGone() {
    trailTookOver(java.time.Duration.ZERO, 0);

    trailer.run();

    verify(ib, never()).placeOrder(any(), any());
  }

  @Test
  void aTakeProfitStillWorkingIsLeftAlone() {
    OrderEntity takeProfit = trailTookOver(java.time.Duration.ZERO, 186);
    takeProfit.setStatus(OrderStatus.Submitted);

    trailer.run();

    verify(ib, never()).placeOrder(any(), any());
  }
}
