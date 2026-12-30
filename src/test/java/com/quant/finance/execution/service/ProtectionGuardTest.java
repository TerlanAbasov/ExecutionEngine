package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.Contract;
import com.ib.client.Order;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.enums.StopMode;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class ProtectionGuardTest {

  private OrderService orders;
  private PositionService positions;
  private PositionCloseService closer;
  private NotificationService notifications;
  private ScheduledExecutorService retries;
  private IBClient ib;
  private ProtectionGuard guard;

  @BeforeEach
  void setUp() {
    orders = mock(OrderService.class);
    positions = mock(PositionService.class);
    closer = mock(PositionCloseService.class);
    notifications = mock(NotificationService.class);
    retries = mock(ScheduledExecutorService.class);
    ib = mock(IBClient.class);
    when(ib.isConnected()).thenReturn(true);
    guard = new ProtectionGuard(orders, positions, closer, notifications, retries);
    ReflectionTestUtils.setField(guard, "ibClient", ib);
    when(orders.buildAndSaveBackupStop(any(), any(), any(), org.mockito.ArgumentMatchers.anyDouble()))
        .thenAnswer(call -> {
      OrderEntity entry = call.getArgument(0);
      return OrderEntity.builder().brokerOrderId(500).symbol(entry.getSymbol()).action(call.getArgument(2))
          .quantity(call.getArgument(3)).orderType(OrderType.STP).parentOrderId(entry.getBrokerOrderId())
          .stopLossPrice(call.getArgument(1)).build();
    });
  }

  /** The BUY MKT entry of 115 SNDK from 2026-12-29, in {@code status}. */
  private OrderEntity entry(OrderStatus status) {
    OrderEntity entry = OrderEntity.builder().brokerOrderId(100).symbol("SNDK").action(Types.Action.BUY)
        .orderType(OrderType.MKT).quantity(115d).contractId(760250490).status(status).stopMode(StopMode.FIXED)
        .build();
    when(orders.findByBrokerOrderId(100)).thenReturn(Optional.of(entry));
    return entry;
  }

  private OrderEntity child(int id, OrderType type) {
    OrderEntity child = OrderEntity.builder().brokerOrderId(id).parentOrderId(100).symbol("SNDK")
        .action(Types.Action.SELL).orderType(type).quantity(115d).stopLossPrice(new BigDecimal("77.37"))
        .status(OrderStatus.Inactive).build();
    when(orders.findByBrokerOrderId(id)).thenReturn(Optional.of(child));
    return child;
  }

  private static com.quant.finance.execution.model.Position position(double quantity) {
    return com.quant.finance.execution.model.Position.builder().symbol("SNDK").securityType("STK")
        .quantity(quantity).build();
  }

  private OrderEntity filledEntryWithStop(int id, String stop) {
    return OrderEntity.builder().brokerOrderId(id).symbol("SNDK").action(Types.Action.BUY).orderType(OrderType.MKT)
        .quantity(115d).status(OrderStatus.Filled).stopMode(StopMode.FIXED).stopLossPrice(new BigDecimal(stop))
        .build();
  }

  private static OrderEntity working(int id, OrderType type, double quantity) {
    return OrderEntity.builder().brokerOrderId(id).parentOrderId(100).symbol("SNDK").action(Types.Action.SELL)
        .orderType(type).quantity(quantity).status(OrderStatus.Submitted).build();
  }

  @Test
  void aPositionWithoutAWorkingStopGetsABackupAtItsEntrysPlannedStop() {
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));
    when(orders.findCancellableOrdersBySymbol("SNDK")).thenReturn(java.util.List.of(working(101, OrderType.LMT, 115)));
    when(orders.findBySymbol("SNDK")).thenReturn(java.util.List.of(filledEntryWithStop(90, "70"),
        filledEntryWithStop(100, "77.37")));

    guard.checkStopCoverage();

    Order backup = sentOrder();
    assertThat(backup.getOrderType()).isEqualTo("STP");
    assertThat(backup.getAction()).isEqualTo("SELL");
    assertThat(backup.auxPrice()).isEqualTo(77.37);
    assertThat(backup.totalQuantity().longValue()).isEqualTo(115);
    verify(notifications).notify(contains("had stops for only 0"));
  }

  @Test
  void aPositionWithAWorkingStopForAllItsSharesIsLeftAlone() {
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));
    when(orders.findCancellableOrdersBySymbol("SNDK")).thenReturn(java.util.List.of(working(102, OrderType.STP, 115)));

    guard.checkStopCoverage();

    verify(ib, never()).placeOrder(any(), any());
    verify(notifications, never()).notify(anyString());
  }

  @Test
  void onlyTheUncoveredSharesGetABackupStop() {
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));
    when(orders.findCancellableOrdersBySymbol("SNDK")).thenReturn(java.util.List.of(working(102, OrderType.TRAIL, 100)));
    when(orders.findBySymbol("SNDK")).thenReturn(java.util.List.of(filledEntryWithStop(100, "77.37")));

    guard.checkStopCoverage();

    assertThat(sentOrder().totalQuantity().longValue()).isEqualTo(15);
  }

  @Test
  void aPositionBeingClosedAtMarketGetsNoStop() {
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));
    OrderEntity exit = OrderEntity.builder().brokerOrderId(300).symbol("SNDK").action(Types.Action.SELL)
        .orderType(OrderType.MKT).quantity(115d).status(OrderStatus.Submitted).build();
    when(orders.findCancellableOrdersBySymbol("SNDK")).thenReturn(java.util.List.of(exit));

    guard.checkStopCoverage();

    verify(ib, never()).placeOrder(any(), any());
  }

  @Test
  void aPositionWhoseLatestEntryHadNoStopIsReportedOnceNotGuessed() {
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));
    when(orders.findCancellableOrdersBySymbol("SNDK")).thenReturn(java.util.List.of());
    OrderEntity manual = OrderEntity.builder().brokerOrderId(200).symbol("SNDK").action(Types.Action.BUY)
        .orderType(OrderType.MKT).quantity(115d).status(OrderStatus.Filled).build();
    when(orders.findBySymbol("SNDK")).thenReturn(java.util.List.of(filledEntryWithStop(100, "77.37"), manual));

    guard.checkStopCoverage();
    guard.checkStopCoverage();

    verify(ib, never()).placeOrder(any(), any());
    verify(notifications, org.mockito.Mockito.times(1)).notify(contains("SNDK position 115 has no stop"));
  }

  @Test
  void aStopEnteredInTwsCountsAndNoBackupIsAdded() {
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));
    when(orders.findCancellableOrdersBySymbol("SNDK")).thenReturn(java.util.List.of());
    var twsStop = new OpenOrderReconciler.IbOpenOrder(0, 0, "SNDK", Types.Action.SELL, OrderType.STP, 115, "Submitted");

    guard.checkStopCoverage(java.util.List.of(twsStop));

    verify(ib, never()).placeOrder(any(), any());
    verify(notifications, never()).notify(anyString());
  }

  @Test
  void ourOwnStopListedByIbIsNotCountedTwice() {
    com.quant.finance.execution.config.ApplicationProperties props =
        new com.quant.finance.execution.config.ApplicationProperties();
    props.getClient().getGateway().setId(7);
    ReflectionTestUtils.setField(guard, "properties", props);
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));
    when(orders.findCancellableOrdersBySymbol("SNDK")).thenReturn(java.util.List.of(working(102, OrderType.STP, 60)));
    when(orders.findBySymbol("SNDK")).thenReturn(java.util.List.of(filledEntryWithStop(100, "77.37")));
    var ours = new OpenOrderReconciler.IbOpenOrder(102, 7, "SNDK", Types.Action.SELL, OrderType.STP, 60, "Submitted");

    guard.checkStopCoverage(java.util.List.of(ours));

    assertThat(sentOrder().totalQuantity().longValue()).isEqualTo(55);
  }

  @Test
  void theCheckWaitsForIb() {
    when(ib.isConnected()).thenReturn(false);
    when(positions.getAll()).thenReturn(java.util.List.of(position(115)));

    guard.checkStopCoverage();

    verify(orders, never()).findCancellableOrdersBySymbol(anyString());
  }

  private Order sentOrder() {
    ArgumentCaptor<Order> order = ArgumentCaptor.forClass(Order.class);
    verify(ib).placeOrder(any(Contract.class), order.capture());
    return order.getValue();
  }

  @Test
  void aRejectedStopOfAFilledEntryIsReplacedByAPlainStopAtTheSamePrice() {
    entry(OrderStatus.Filled);

    guard.onProtectiveRejected(child(102, OrderType.STP), "Invalid value in field # 6269");

    Order backup = sentOrder();
    assertThat(backup.orderId()).isEqualTo(500);
    assertThat(backup.getAction()).isEqualTo("SELL");
    assertThat(backup.getOrderType()).isEqualTo("STP");
    assertThat(backup.auxPrice()).isEqualTo(77.37);
    assertThat(backup.totalQuantity().longValue()).isEqualTo(115);
    assertThat(backup.getTif()).isEqualTo("GTC");
    assertThat(backup.parentId()).isZero();
    assertThat(backup.ocaGroup()).isNullOrEmpty();
    assertThat(backup.transmit()).isTrue();
    verify(notifications).notify(contains("sent backup stop 500"));
  }

  @Test
  void aStopRejectedBeforeTheEntryFillsIsReplacedWhenItFills() {
    OrderEntity entry = entry(OrderStatus.Submitted);
    guard.onProtectiveRejected(child(102, OrderType.STP), "rejected");
    verify(ib, never()).placeOrder(any(), any()); // a lone stop now could open a short if the entry never fills

    entry.setStatus(OrderStatus.Filled);
    guard.onOrderFilled(new OrderFilledEvent(100));

    assertThat(sentOrder().auxPrice()).isEqualTo(77.37);
  }

  @Test
  void aRejectedBackupStopClosesThePosition() {
    entry(OrderStatus.Filled);
    guard.onProtectiveRejected(child(102, OrderType.STP), "rejected");
    OrderEntity backup = child(500, OrderType.STP);
    when(closer.close("SNDK", ProtectionGuard.PLACER)).thenReturn("Closing SNDK");

    guard.onProtectiveRejected(backup, "rejected again");

    verify(closer).close("SNDK", ProtectionGuard.PLACER);
    verify(notifications).notify(contains("SNDK closed at market"));
  }

  @Test
  void aCloseIsRetriedWhileIbHasNotReportedThePositionYet() {
    entry(OrderStatus.Filled);
    guard.onProtectiveRejected(child(102, OrderType.STP), "rejected");
    when(closer.close(anyString(), anyString()))
        .thenThrow(new PositionCloseService.CloseRefusedException("No open position in SNDK"));

    guard.onProtectiveRejected(child(500, OrderType.STP), "rejected again");

    verify(retries).schedule(any(Runnable.class), eq(5L), eq(TimeUnit.SECONDS));
  }

  @Test
  void aRejectedTakeProfitLeavesTheStopAlone() {
    entry(OrderStatus.Filled);

    guard.onProtectiveRejected(child(101, OrderType.LMT), "rejected");

    verify(ib, never()).placeOrder(any(), any());
    verify(closer, never()).close(anyString(), anyString());
  }

  @Test
  void aFilledExitCancelsTheProtectiveOrdersOfEarlierEntries() {
    OrderEntity exit = OrderEntity.builder().brokerOrderId(300).symbol("SNDK").action(Types.Action.SELL)
        .orderType(OrderType.LMT).build(); // no parent, no stop mode: an exit
    when(orders.findByBrokerOrderId(300)).thenReturn(Optional.of(exit));

    guard.onOrderFilled(new OrderFilledEvent(300));

    verify(orders).cancelProtectiveOrdersOlderThan("SNDK", 300);
  }

  @Test
  void aFilledProtectiveOrderCancelsTheWorkingExits() {
    child(102, OrderType.STP);

    guard.onOrderFilled(new OrderFilledEvent(102));

    verify(orders).cancelWorkingExits("SNDK", 100);
    verify(orders).cancelOtherProtectiveOrders("SNDK", 100, 102); // a backup stop is outside IB's OCA group
    verify(orders, never()).cancelProtectiveOrdersOlderThan(anyString(), org.mockito.ArgumentMatchers.anyInt());
    verify(retries, never()).schedule(any(Runnable.class), anyLong(), any());
  }

  @Test
  void aRejectedTrailingStopKeepsTheFixedStopAndSendsNoBackup() {
    OrderEntity trail = OrderEntity.builder().brokerOrderId(700).parentOrderId(100).symbol("SNDK")
        .action(Types.Action.SELL).orderType(OrderType.TRAIL).createdBy(StopTrailer.PLACER).build();

    guard.onProtectiveRejected(trail, "code=201");

    verify(orders, never()).buildAndSaveBackupStop(any(), any(), any(), org.mockito.ArgumentMatchers.anyDouble());
    verify(ib, never()).placeOrder(any(Contract.class), any(Order.class));
    verify(retries, never()).schedule(any(Runnable.class), anyLong(), any());
  }
}
