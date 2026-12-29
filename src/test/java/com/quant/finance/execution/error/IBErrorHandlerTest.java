package com.quant.finance.execution.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.marketdata.IbMarketDataService;
import com.quant.finance.execution.service.NotificationService;
import com.quant.finance.execution.service.OrderService;
import com.quant.finance.execution.service.ProtectionGuard;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IBErrorHandlerTest {

  private OrderService orders;
  private NotificationService notifications;
  private IbMarketDataService marketData;
  private ProtectionGuard guard;
  private IBErrorHandler handler;

  @BeforeEach
  void setUp() {
    orders = mock(OrderService.class);
    notifications = mock(NotificationService.class);
    marketData = mock(IbMarketDataService.class);
    guard = mock(ProtectionGuard.class);
    ApplicationProperties properties = new ApplicationProperties();
    properties.getParams().setIbNotificationCooldown(0L);
    handler = new IBErrorHandler(orders, notifications, properties, marketData, guard);
  }

  @Test
  void aMarketDataRequestsErrorGoesToMarketDataOnly() {
    when(marketData.onError(4711, 200, "No security definition has been found")).thenReturn(true);

    handler.handleError(4711, 0L, 200, "No security definition has been found", null);

    verifyNoInteractions(orders, notifications);
  }

  @Test
  void anOrdersErrorStillReachesTheOrder() {
    when(marketData.onError(anyInt(), anyInt(), anyString())).thenReturn(false);
    when(orders.findByBrokerOrderId(17)).thenReturn(Optional.empty());

    handler.handleError(17, 0L, 201, "Order rejected", null);

    verify(orders).findByBrokerOrderId(17);
    verify(notifications).notify(contains("Order rejected"));
  }

  @Test
  void lostConnectivityDropsMarketDataStreams() {
    handler.handleError(-1, 0L, 1100, "Connectivity between IB and TWS has been lost", null);
    handler.handleError(-1, 0L, 1101, "Connectivity restored - data lost", null);

    verify(marketData).onConnectionLost("IB code 1100");
    verify(marketData).onConnectionLost("IB code 1101");
  }

  @Test
  void restoredConnectivityWithDataKeptLeavesStreamsAlone() {
    handler.handleError(-1, 0L, 1102, "Connectivity restored - data maintained", null);

    verify(marketData, never()).onConnectionLost(anyString());
  }

  private static com.quant.finance.execution.entity.OrderEntity protectiveStop() {
    return com.quant.finance.execution.entity.OrderEntity.builder()
        .brokerOrderId(102)
        .parentOrderId(100)
        .symbol("AAPL")
        .action(com.ib.client.Types.Action.SELL)
        .orderType(com.ib.client.OrderType.TRAIL)
        .build();
  }

  @Test
  void aRejectedProtectiveOrderRaisesTheAlarmEvenRightAfterAnotherNotice() {
    ApplicationProperties properties = new ApplicationProperties();
    properties.getParams().setIbNotificationCooldown(3_600_000L); // throttled: only the first plain notice goes out
    handler = new IBErrorHandler(orders, notifications, properties, marketData, guard);
    when(marketData.onError(anyInt(), anyInt(), anyString())).thenReturn(false);
    when(orders.findByBrokerOrderId(17)).thenReturn(Optional.empty());
    when(orders.findByBrokerOrderId(102)).thenReturn(Optional.of(protectiveStop()));

    handler.handleError(17, 0L, 110, "The price does not conform to the minimum price variation", null);
    handler.handleError(102, 0L, 201, "Order rejected - reason: invalid trailing percent", null);

    verify(notifications).notify(contains("PROTECTIVE ORDER PROBLEM for AAPL"));
  }

  @Test
  void aTooLateCancelOfAProtectiveOrderIsNoAlarm() {
    when(marketData.onError(anyInt(), anyInt(), anyString())).thenReturn(false);
    when(orders.findByBrokerOrderId(102)).thenReturn(Optional.of(protectiveStop()));

    handler.handleError(102, 0L, 10148, "OrderId 102 that needs to be cancelled can not be cancelled, state: Filled",
        null);

    verify(notifications, never()).notify(contains("PROTECTIVE ORDER PROBLEM"));
  }

  @Test
  void aRejectedProtectiveOrderGoesToTheGuardWithIbsAdvancedReason() {
    when(marketData.onError(anyInt(), anyInt(), anyString())).thenReturn(false);
    com.quant.finance.execution.entity.OrderEntity stop = protectiveStop();
    when(orders.findByBrokerOrderId(102)).thenReturn(Optional.of(stop));

    handler.handleError(102, 0L, 201, "Order rejected - reason:Invalid value in field # 6269", "{\"reason\":\"x\"}");

    verify(guard).onProtectiveRejected(org.mockito.ArgumentMatchers.eq(stop), contains("advanced={\"reason\":\"x\"}"));
  }

  @Test
  void otherErrorsOfAProtectiveOrderOnlyRaiseTheAlarm() {
    when(marketData.onError(anyInt(), anyInt(), anyString())).thenReturn(false);
    when(orders.findByBrokerOrderId(102)).thenReturn(Optional.of(protectiveStop()));

    handler.handleError(102, 0L, 110, "The price does not conform to the minimum price variation", null);

    verify(notifications).notify(contains("PROTECTIVE ORDER PROBLEM"));
    verify(guard, never()).onProtectiveRejected(any(), anyString());
  }

  @Test
  void reconnectWaitsDoubleUpToTheConfiguredMaximum() {
    assertThat(IBErrorHandler.FIRST_RECONNECT_DELAY_MS).isEqualTo(5_000);
    assertThat(IBErrorHandler.nextReconnectDelay(5_000, 600_000)).isEqualTo(10_000);
    assertThat(IBErrorHandler.nextReconnectDelay(400_000, 600_000)).isEqualTo(600_000);
  }
}
