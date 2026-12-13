package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.ib.client.Types.TimeInForce;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.dto.api.ManualOrderRequest;
import com.quant.finance.execution.dto.api.OrderDto;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.StrategyStatus;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.OrderRepository;
import com.quant.finance.execution.repository.StrategyRepository;
import io.micrometer.tracing.Tracer;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.server.ResponseStatusException;

class ManualOrderServiceTest {

  private OrderRepository orders;
  private StrategyRepository strategies;
  private PositionService positions;
  private KillSwitchGuard killSwitches;
  private ContractService contracts;
  private IBClient ib;
  private ManualOrderService service;

  @BeforeEach
  void setUp() {
    orders = mock(OrderRepository.class);
    strategies = mock(StrategyRepository.class);
    positions = mock(PositionService.class);
    killSwitches = mock(KillSwitchGuard.class);
    contracts = mock(ContractService.class);
    ib = mock(IBClient.class);
    service = new ManualOrderService(orders, strategies, positions, killSwitches, contracts,
        mock(NotificationService.class), mock(ApplicationEventPublisher.class), mock(Tracer.class), ib);
    when(ib.isConnected()).thenReturn(true);
    when(killSwitches.blockingReason(any(), anyString())).thenReturn(Optional.empty());
    when(orders.save(any())).thenAnswer(i -> i.getArgument(0));
    when(contracts.requestContract(anyString(), anyString())).thenReturn(new CompletableFuture<>());
  }

  @Test
  void savesTheOrderAsGivenAndLooksUpTheContract() {
    OrderDto order = service.place(request(Action.BUY, 10d, OrderType.LMT, "187.5", null, null), "alice");

    assertThat(order.symbol()).isEqualTo("AAPL");
    assertThat(order.quantity()).isEqualTo(10d);
    assertThat(order.orderType()).isEqualTo("LMT");
    assertThat(order.limitPrice()).isEqualByComparingTo("187.5");
    assertThat(order.createdBy()).isEqualTo("alice");
    assertThat(order.strategyName()).isNull();
    verify(contracts).requestContract("AAPL", "STK");
  }

  @Test
  void limitOrderWithoutLimitPriceIsABadRequest() {
    assertThatThrownBy(() -> service.place(request(Action.BUY, 10d, OrderType.LMT, null, null, null), "alice"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("needs a limit price");
    verify(orders, never()).save(any());
  }

  @Test
  void stopOrderNeedsAStopPriceAndMarketTakesNone() {
    assertThatThrownBy(() -> service.place(request(Action.SELL, 5d, OrderType.STP, null, null, null), "alice"))
        .hasMessageContaining("needs a stop price");
    assertThatThrownBy(() -> service.place(request(Action.SELL, 5d, OrderType.MKT, "10", null, null), "alice"))
        .hasMessageContaining("takes no limit price");
  }

  @Test
  void fractionalSharesAndOtherSidesAreRefused() {
    assertThatThrownBy(() -> service.place(request(Action.BUY, 1.5, OrderType.MKT, null, null, null), "alice"))
        .hasMessageContaining("whole number");
    assertThatThrownBy(() -> service.place(request(Action.SSHORT, 1d, OrderType.MKT, null, null, null), "alice"))
        .hasMessageContaining("BUY or SELL");
  }

  @Test
  void killSwitchRefusesTheOrder() {
    when(killSwitches.blockingReason(any(), eq("AAPL"))).thenReturn(Optional.of("Global kill switch is active"));

    assertThatThrownBy(() -> service.place(request(Action.BUY, 1d, OrderType.MKT, null, null, null), "alice"))
        .isInstanceOf(ManualOrderService.OrderRefusedException.class).hasMessage("Global kill switch is active");
    verify(orders, never()).save(any());
  }

  @Test
  void noIbConnectionRefusesTheOrder() {
    when(ib.isConnected()).thenReturn(false);

    assertThatThrownBy(() -> service.place(request(Action.BUY, 1d, OrderType.MKT, null, null, null), "alice"))
        .isInstanceOf(ManualOrderService.OrderRefusedException.class).hasMessageContaining("Not connected");
  }

  @Test
  void stoppedStrategyMayOnlyReduceAPosition() {
    StrategyEntity stopped = StrategyEntity.builder().id(3).name("trend").status(StrategyStatus.STOPPED).build();
    when(strategies.findByName("trend")).thenReturn(Optional.of(stopped));
    when(positions.getPositionBySymbol("AAPL")).thenReturn(Position.builder().symbol("AAPL").quantity(10d).build());

    assertThatThrownBy(() -> service.place(request(Action.BUY, 1d, OrderType.MKT, null, null, "trend"), "alice"))
        .isInstanceOf(ManualOrderService.OrderRefusedException.class).hasMessageContaining("stopped");

    OrderDto sell = service.place(request(Action.SELL, 10d, OrderType.MKT, null, null, "trend"), "alice");
    assertThat(sell.strategyName()).isEqualTo("trend");
  }

  @Test
  void unknownStrategyIsNotFound() {
    when(strategies.findByName("nope")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.place(request(Action.BUY, 1d, OrderType.MKT, null, null, "nope"), "alice"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("not found");
  }

  @Test
  void symbolsAreUpperCasedTheEnglishWayWhateverTheHostLocale() {
    Locale original = Locale.getDefault();
    Locale.setDefault(Locale.forLanguageTag("az-AZ")); // would turn "ibm" into "İBM"
    try {
      OrderDto order = service.place(new ManualOrderRequest(" ibm ", Action.BUY, 1d, OrderType.MKT, null, null,
          TimeInForce.DAY, null), "alice");

      assertThat(order.symbol()).isEqualTo("IBM");
      verify(contracts).requestContract("IBM", "STK");
    } finally {
      Locale.setDefault(original);
    }
  }

  private static ManualOrderRequest request(Action side, Double quantity, OrderType type, String limit, String stop,
                                            String strategy) {
    return new ManualOrderRequest(" aapl ", side, quantity, type, limit != null ? new BigDecimal(limit) : null,
        stop != null ? new BigDecimal(stop) : null, TimeInForce.DAY, strategy);
  }
}
