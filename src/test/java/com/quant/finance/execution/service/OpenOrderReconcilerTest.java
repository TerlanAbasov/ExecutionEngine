package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.Order;
import com.ib.client.OrderState;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.entity.OrderEntity;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class OpenOrderReconcilerTest {

  private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");
  private static final int OUR_CLIENT = 7;

  private OrderService orders;
  private ProtectionGuard guard;
  private NotificationService notifications;
  private IBClient ib;
  private OpenOrderReconciler reconciler;

  /** Runs submitted work at once, on the calling thread. */
  private static final class DirectExecutor extends AbstractExecutorService {
    @Override
    public void execute(Runnable command) {
      command.run();
    }

    @Override
    public void shutdown() {
    }

    @Override
    public List<Runnable> shutdownNow() {
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return false;
    }

    @Override
    public boolean isTerminated() {
      return false;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return true;
    }
  }

  @BeforeEach
  void setUp() {
    orders = mock(OrderService.class);
    guard = mock(ProtectionGuard.class);
    notifications = mock(NotificationService.class);
    ib = mock(IBClient.class);
    when(ib.isConnected()).thenReturn(true);
    ApplicationProperties properties = new ApplicationProperties();
    properties.getClient().getGateway().setId(OUR_CLIENT);
    reconciler = new OpenOrderReconciler(orders, guard, notifications, properties, new DirectExecutor(),
        Clock.fixed(NOW, ZoneId.systemDefault()));
    ReflectionTestUtils.setField(reconciler, "ibClient", ib);
  }

  private static OrderEntity row(int id, OrderStatus status, int minutesAgo) {
    return OrderEntity.builder().brokerOrderId(id).symbol("AAOI").action(Action.BUY).orderType(OrderType.STP)
        .quantity(2258d).status(status)
        .updatedAt(LocalDateTime.ofInstant(NOW.minusSeconds(60L * minutesAgo), ZoneId.systemDefault())).build();
  }

  private void ibLists(int orderId, int clientId, OrderType type, String status) {
    Contract contract = new Contract();
    contract.symbol("AAOI");
    Order order = new Order();
    order.orderId(orderId);
    order.clientId(clientId);
    order.action(Action.BUY);
    order.orderType(type);
    order.totalQuantity(Decimal.get(2826));
    OrderState state = mock(OrderState.class);
    when(state.status()).thenReturn(OrderStatus.get(status));
    reconciler.onOpenOrder(orderId, contract, order, state);
  }

  private void snapshot(Runnable listing) {
    reconciler.refresh();
    listing.run();
    reconciler.onOpenOrderEnd();
  }

  @Test
  void aRowIbNoLongerListsIsCancelledAfterTwoListsInARow() {
    OrderEntity stale = row(1011363524, OrderStatus.Submitted, 60);
    when(orders.findCancellableOrders()).thenReturn(List.of(stale));

    snapshot(() -> { });
    verify(orders, never()).markGoneFromIb(any(), anyString());

    snapshot(() -> { });
    verify(orders).markGoneFromIb(eq(stale), contains("Not open at IB"));
    verify(notifications).notify(contains("1011363524"));
  }

  @Test
  void aRowIbListsIsKeptAndItsMissCountForgotten() {
    OrderEntity live = row(500, OrderStatus.Submitted, 60);
    when(orders.findCancellableOrders()).thenReturn(List.of(live));

    snapshot(() -> { });
    snapshot(() -> ibLists(500, OUR_CLIENT, OrderType.STP, "Submitted"));
    snapshot(() -> { });

    verify(orders, never()).markGoneFromIb(any(), anyString());
  }

  @Test
  void aJustSentRowIsLeftAlone() {
    when(orders.findCancellableOrders()).thenReturn(List.of(row(600, OrderStatus.ApiPending, 1)));

    snapshot(() -> { });
    snapshot(() -> { });

    verify(orders, never()).markGoneFromIb(any(), anyString());
  }

  @Test
  void theSameIdFromAnotherClientDoesNotKeepOurRow() {
    OrderEntity stale = row(500, OrderStatus.Submitted, 60);
    when(orders.findCancellableOrders()).thenReturn(List.of(stale));

    snapshot(() -> ibLists(500, 99, OrderType.STP, "Submitted"));
    snapshot(() -> ibLists(500, 99, OrderType.STP, "Submitted"));

    verify(orders).markGoneFromIb(eq(stale), anyString());
  }

  @Test
  void theStopCheckGetsIbsWorkingOrders() {
    when(orders.findCancellableOrders()).thenReturn(List.of());

    snapshot(() -> {
      ibLists(0, 0, OrderType.STP, "Submitted");
      ibLists(1, 0, OrderType.LMT, "Filled"); // not working: left out
    });

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<OpenOrderReconciler.IbOpenOrder>> listed = ArgumentCaptor.forClass(List.class);
    verify(guard).checkStopCoverage(listed.capture());
    assertThat(listed.getValue()).singleElement().satisfies(o -> {
      assertThat(o.symbol()).isEqualTo("AAOI");
      assertThat(o.type()).isEqualTo(OrderType.STP);
      assertThat(o.quantity()).isEqualTo(2826);
    });
  }

  @Test
  void anotherRequestsListIsIgnored() {
    reconciler.onOpenOrderEnd(); // e.g. the end of /openorders

    verify(guard, never()).checkStopCoverage(anyList());
    verify(orders, never()).findCancellableOrders();
  }

  @Test
  void aRequestStillRunningIsNotRepeated() {
    reconciler.refresh();
    reconciler.refresh();

    verify(ib, times(1)).requestAllOpenOrders();
  }

  @Test
  void nothingIsAskedWithoutIb() {
    when(ib.isConnected()).thenReturn(false);

    reconciler.refresh();

    verify(ib, never()).requestAllOpenOrders();
    assertThat(reconciler.isCollecting()).isFalse();
  }
}
