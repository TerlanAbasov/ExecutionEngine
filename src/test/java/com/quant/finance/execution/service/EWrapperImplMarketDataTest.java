package com.quant.finance.execution.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.ib.client.Bar;
import com.ib.client.Decimal;
import com.ib.client.TickAttrib;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.error.IBErrorHandler;
import com.quant.finance.execution.marketdata.IbMarketDataService;
import org.junit.jupiter.api.Test;

/** IB's market-data callbacks reach IbMarketDataService unchanged. */
class EWrapperImplMarketDataTest {

  private final IbMarketDataService marketData = mock(IbMarketDataService.class);
  private final OrderService orders = mock(OrderService.class);
  private final EWrapperImpl wrapper = new EWrapperImpl(mock(NotificationService.class), new ApplicationProperties(),
      mock(PositionService.class), mock(PnlService.class), mock(ContractService.class), orders,
      mock(ExecutionService.class), mock(IBErrorHandler.class), mock(AccountService.class), marketData);

  @Test
  void barsTicksAndConnectionLossAreHandedOn() {
    Bar bar = new Bar("1765119540", 1, 2, 0.5, 1.5, Decimal.get(100), 3, Decimal.get(1.2));

    wrapper.historicalData(7, bar);
    wrapper.historicalDataUpdate(7, bar);
    wrapper.historicalDataEnd(7, "start", "end");
    wrapper.tickPrice(8, 4, 201.5, new TickAttrib());
    wrapper.tickSnapshotEnd(8);
    wrapper.connectionClosed();

    verify(marketData).onHistoricalData(7, bar);
    verify(marketData).onHistoricalDataUpdate(7, bar);
    verify(marketData).onHistoricalDataEnd(7);
    verify(marketData).onTickPrice(8, 4, 201.5);
    verify(marketData).onTickSnapshotEnd(8);
    verify(marketData).onConnectionLost("connection closed");
  }

  @Test
  void anOpenOrderIsKnownByTheIdIbPassesNotTheOrdersOwn() {
    com.ib.client.Order order = new com.ib.client.Order(); // this API version leaves orderId() at 0
    order.trailStopPrice(98.5);
    org.mockito.Mockito.when(orders.findTraceContext(org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(OrderService.TraceContext.NONE);

    wrapper.openOrder(1011363563, new com.ib.client.Contract(), order, mock(com.ib.client.OrderState.class));

    verify(orders).recordReportedStop(1011363563, 98.5);
  }
}
