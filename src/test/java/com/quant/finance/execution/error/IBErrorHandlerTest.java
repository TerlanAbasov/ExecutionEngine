package com.quant.finance.execution.error;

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
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IBErrorHandlerTest {

  private OrderService orders;
  private NotificationService notifications;
  private IbMarketDataService marketData;
  private IBErrorHandler handler;

  @BeforeEach
  void setUp() {
    orders = mock(OrderService.class);
    notifications = mock(NotificationService.class);
    marketData = mock(IbMarketDataService.class);
    ApplicationProperties properties = new ApplicationProperties();
    properties.getParams().setIbNotificationCooldown(0L);
    handler = new IBErrorHandler(orders, notifications, properties, marketData);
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
}
