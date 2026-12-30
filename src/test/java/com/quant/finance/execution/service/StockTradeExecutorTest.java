package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.Contract;
import com.ib.client.ContractDetails;
import com.ib.client.Order;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import com.quant.finance.execution.repository.OrderRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

class StockTradeExecutorTest {

  private OrderService orderService;
  private NotificationService notifications;
  private IBClient ib;
  private StockTradeExecutor executor;
  private ContractDetails details;
  private final AtomicInteger nextChildId = new AtomicInteger(201);

  @BeforeEach
  void setUp() {
    orderService = mock(OrderService.class);
    notifications = mock(NotificationService.class);
    ib = mock(IBClient.class);
    executor = new StockTradeExecutor(mock(OrderRepository.class), orderService, notifications,
        mock(EWrapperImpl.class), mock(AlertService.class), mock(StrategyService.class));
    ReflectionTestUtils.setField(executor, "ibClient", ib);
    Contract contract = new Contract();
    contract.symbol("AAPL");
    details = new ContractDetails();
    details.contract(contract);
    // children get ids 201, 202, ... and carry what the service would store
    when(orderService.buildAndSaveChildOrder(any(), any(), any())).thenAnswer(call -> {
      OrderEntity parent = call.getArgument(0);
      return OrderEntity.builder()
          .brokerOrderId(nextChildId.getAndIncrement())
          .symbol(parent.getSymbol())
          .action(call.getArgument(2))
          .quantity(parent.getQuantity())
          .parentOrderId(parent.getBrokerOrderId())
          .build();
    });
  }

  private static StrategyEntity strategy(StopMode stop, String trail, String activation, TakeProfitMode takeProfit,
                                         String lockIn) {
    return StrategyEntity.builder()
        .name("kalman")
        .stopLossPercentage(new BigDecimal("1"))
        .takeProfitPercentage(new BigDecimal("10"))
        .stopMode(stop)
        .trailingStopPercentage(trail == null ? null : new BigDecimal(trail))
        .trailActivationPercentage(activation == null ? null : new BigDecimal(activation))
        .takeProfitMode(takeProfit)
        .lockInTrailingPercentage(lockIn == null ? null : new BigDecimal(lockIn))
        .build();
  }

  /** A BUY MKT entry of 10 AAPL as OrderService builds it: fixed target 110 and stop 99 from the bar. */
  private static OrderEntity entry(StrategyEntity strategy) {
    return OrderEntity.builder()
        .brokerOrderId(100)
        .symbol("AAPL")
        .action(Types.Action.BUY)
        .orderType(OrderType.MKT)
        .quantity(10d)
        .takeProfitPrice(new BigDecimal("110"))
        .stopLossPrice(new BigDecimal("99"))
        .stopMode(strategy.getStopMode())
        .takeProfitMode(strategy.getTakeProfitMode())
        .build();
  }

  private List<Order> sentOrders(int count) {
    ArgumentCaptor<Order> orders = ArgumentCaptor.forClass(Order.class);
    verify(ib, times(count)).placeOrder(any(Contract.class), orders.capture());
    return orders.getAllValues();
  }

  private void place(OrderEntity order, StrategyEntity strategy) {
    executor.place(order, strategy, details, new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"));
  }

  @Test
  void aFixedBracketHoldsTheEntryAndTransmitsWithTheStopAndBothChildrenAreGtc() {
    StrategyEntity strategy = strategy(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null);

    place(entry(strategy), strategy);

    List<Order> sent = sentOrders(3);
    Order parent = sent.get(0);
    Order takeProfit = sent.get(1);
    Order stop = sent.get(2);
    assertThat(parent.orderId()).isEqualTo(100);
    assertThat(parent.transmit()).isFalse();
    assertThat(parent.tif()).isEqualTo(Types.TimeInForce.DAY);

    assertThat(takeProfit.orderType()).isEqualTo(OrderType.LMT);
    assertThat(takeProfit.action()).isEqualTo(Types.Action.SELL);
    assertThat(takeProfit.lmtPrice()).isEqualTo(110.0);
    assertThat(takeProfit.transmit()).isFalse();

    assertThat(stop.orderType()).isEqualTo(OrderType.STP);
    assertThat(stop.auxPrice()).isEqualTo(99.0);
    assertThat(stop.transmit()).isTrue();
    assertThat(stop.triggerPrice()).isEqualTo(Double.MAX_VALUE); // no adjustment

    for (Order child : List.of(takeProfit, stop)) {
      assertThat(child.parentId()).isEqualTo(100);
      assertThat(child.tif()).isEqualTo(Types.TimeInForce.GTC);
      assertThat(child.outsideRth()).isFalse();
      assertThat(child.ocaGroup()).isEqualTo("BRACKET_100");
      assertThat(child.totalQuantity().longValue()).isEqualTo(10);
    }
    verify(orderService).applyProtection(any(), any());
    verify(notifications).notify(org.mockito.ArgumentMatchers.contains("stop: fixed 99"));
  }

  @Test
  void aTrailingStopWithoutTakeProfitIsOneTrailChildThatTransmits() {
    StrategyEntity strategy = strategy(StopMode.TRAILING, "1", null, TakeProfitMode.NONE, null);

    place(entry(strategy), strategy);

    List<Order> sent = sentOrders(2);
    assertThat(sent.get(0).transmit()).isFalse();
    Order stop = sent.get(1);
    assertThat(stop.orderType()).isEqualTo(OrderType.TRAIL);
    assertThat(stop.trailingPercent()).isEqualTo(1.0);
    assertThat(stop.trailStopPrice()).isEqualTo(Double.MAX_VALUE); // IB starts it from the market at the fill
    assertThat(stop.auxPrice()).isEqualTo(Double.MAX_VALUE); // percent, not an amount
    assertThat(stop.action()).isEqualTo(Types.Action.SELL);
    assertThat(stop.tif()).isEqualTo(Types.TimeInForce.GTC);
    assertThat(stop.transmit()).isTrue();
  }

  @Test
  void fixedThenTrailSendsAStopWithAnAdjustmentToTrail() {
    StrategyEntity strategy = strategy(StopMode.FIXED_THEN_TRAIL, "1", "3", TakeProfitMode.FIXED, null);

    place(entry(strategy), strategy);

    Order stop = sentOrders(3).get(2);
    assertThat(stop.orderType()).isEqualTo(OrderType.STP);
    assertThat(stop.auxPrice()).isEqualTo(99.0);
    assertThat(stop.triggerPrice()).isEqualTo(103.0);
    assertThat(stop.adjustedOrderType()).isEqualTo(OrderType.TRAIL);
    assertThat(stop.adjustedStopPrice()).isEqualTo(101.97);
    assertThat(stop.adjustableTrailingUnit()).isEqualTo(1);
    assertThat(stop.adjustedTrailingAmount()).isEqualTo(1.0);
    assertThat(stop.transmit()).isTrue();
  }

  @Test
  void trailAfterTargetSendsNoLimitOnlyTheStopThatTightensAtTheTarget() {
    StrategyEntity strategy = strategy(StopMode.FIXED, null, null, TakeProfitMode.TRAIL_AFTER_TARGET, "0.5");

    place(entry(strategy), strategy);

    List<Order> sent = sentOrders(2);
    Order stop = sent.get(1);
    assertThat(stop.orderType()).isEqualTo(OrderType.STP);
    assertThat(stop.triggerPrice()).isEqualTo(110.0);
    assertThat(stop.adjustedTrailingAmount()).isEqualTo(0.5);
    assertThat(stop.transmit()).isTrue();
  }

  @Test
  void aShortEntrysProtectionBuysBack() {
    StrategyEntity strategy = strategy(StopMode.TRAILING, "2", null, TakeProfitMode.NONE, null);
    OrderEntity shortEntry = entry(strategy);
    shortEntry.setAction(Types.Action.SELL);
    shortEntry.setTakeProfitPrice(new BigDecimal("90"));
    shortEntry.setStopLossPrice(new BigDecimal("101"));

    place(shortEntry, strategy);

    Order stop = sentOrders(2).get(1);
    assertThat(stop.action()).isEqualTo(Types.Action.BUY);
    assertThat(stop.orderType()).isEqualTo(OrderType.TRAIL);
    assertThat(stop.trailingPercent()).isEqualTo(2.0);
  }

  @Test
  void anEntryWhoseStopCantBePlannedIsNotSentAtAll() {
    StrategyEntity strategy = strategy(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null);
    OrderEntity order = entry(strategy);
    order.setStopLossPrice(new BigDecimal("100.5")); // above the expected entry of 100

    assertThatThrownBy(() -> place(order, strategy)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not sent");

    verify(ib, never()).placeOrder(any(), any());
    verify(orderService).markNotSent(eq(order), anyString());
  }

  @Test
  void anExitCancelsTheOldProtectiveOrdersFirstAndGoesOutAlone() {
    StrategyEntity strategy = strategy(StopMode.TRAILING, "1", null, TakeProfitMode.NONE, null);
    OrderEntity exit = OrderEntity.builder()
        .brokerOrderId(300)
        .symbol("AAPL")
        .action(Types.Action.SELL)
        .orderType(OrderType.MKT)
        .quantity(10d)
        .build(); // no stop mode: an exit
    when(orderService.cancelProtectiveOrders("AAPL")).thenReturn(2);

    place(exit, strategy);

    InOrder order = inOrder(orderService, ib);
    order.verify(orderService).cancelProtectiveOrders("AAPL");
    ArgumentCaptor<Order> sent = ArgumentCaptor.forClass(Order.class);
    order.verify(ib).placeOrder(any(Contract.class), sent.capture());
    assertThat(sent.getValue().orderId()).isEqualTo(300);
    assertThat(sent.getValue().transmit()).isTrue();
    verify(ib, times(1)).placeOrder(any(), any());
    verify(orderService, never()).buildAndSaveChildOrder(any(), any(), any());
  }

  @Test
  void aLimitExitGoesOutWithTheProtectiveOrdersStillWorking() {
    StrategyEntity strategy = strategy(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null);
    OrderEntity exit = OrderEntity.builder()
        .brokerOrderId(300)
        .symbol("AAPL")
        .action(Types.Action.SELL)
        .orderType(OrderType.LMT)
        .limitPrice(new BigDecimal("86.44"))
        .quantity(10d)
        .build(); // no stop mode: an exit

    place(exit, strategy);

    verify(orderService, never()).cancelProtectiveOrders(anyString());
    assertThat(sentOrders(1).get(0).orderId()).isEqualTo(300);
  }

  @Test
  void theExpectedEntryIsTheLimitPriceElseTheCloseElseTheBarsFarSide() {
    OrderEntity limit = OrderEntity.builder().action(Types.Action.BUY).limitPrice(new BigDecimal("100.5")).build();
    OrderEntity market = OrderEntity.builder().action(Types.Action.BUY).build();
    OrderEntity shortMarket = OrderEntity.builder().action(Types.Action.SELL).build();
    BigDecimal high = new BigDecimal("102");
    BigDecimal low = new BigDecimal("98");

    assertThat(StockTradeExecutor.expectedEntry(limit, high, low, new BigDecimal("100"))).isEqualByComparingTo("100.5");
    assertThat(StockTradeExecutor.expectedEntry(market, high, low, new BigDecimal("100"))).isEqualByComparingTo("100");
    assertThat(StockTradeExecutor.expectedEntry(market, high, low, null)).isEqualByComparingTo("102");
    assertThat(StockTradeExecutor.expectedEntry(shortMarket, high, low, null)).isEqualByComparingTo("98");
  }

  @Test
  void anExtendedHoursEntryGoesOutWithOutsideRthAndARegularOneWithout() {
    StrategyEntity strategy = strategy(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null);
    OrderEntity order = entry(strategy);
    order.setOrderType(OrderType.LMT);
    order.setLimitPrice(new BigDecimal("100"));

    assertThat(executor.createParentOrder(order, details).outsideRth()).isFalse();
    order.setOutsideRth(true);
    assertThat(executor.createParentOrder(order, details).outsideRth()).isTrue();
  }
}
