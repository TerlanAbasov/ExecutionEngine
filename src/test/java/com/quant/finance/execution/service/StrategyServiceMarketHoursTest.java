package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ib.client.ContractDetails;
import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.marketdata.MarketHoursService;
import com.quant.finance.execution.marketdata.TradingHours;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.StrategyRepository;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StrategyServiceMarketHoursTest {

  private static final Instant PRE_MARKET = Instant.parse("2026-12-30T11:29:00Z"); // 06:29 New York
  private static final Instant OVERNIGHT = Instant.parse("2026-12-30T04:15:00Z"); // 23:15 the evening before
  private static final Instant REGULAR = Instant.parse("2026-12-30T15:00:00Z"); // 10:00

  private MarketHoursService marketHours;
  private StrategyService service;
  private final StrategyEntity kalman = StrategyEntity.builder().id(3).name("kalman_trend")
      .buyOrderType(OrderType.MKT).sellOrderType(OrderType.LMT).build();

  @BeforeEach
  void setUp() {
    marketHours = mock(MarketHoursService.class);
    service = new StrategyService(mock(StrategyRepository.class), mock(NotificationService.class),
        mock(PositionService.class), mock(AlertService.class), mock(ContractService.class), mock(TradeService.class),
        mock(KillSwitchGuard.class), marketHours, mock(OrderService.class),
        mock(EndOfDayCloseService.class));
    ContractDetails details = new ContractDetails();
    details.timeZoneId("US/Eastern");
    details.liquidHours("20261230:0930-20261230:1600");
    details.tradingHours("20261230:0400-20261230:2000");
    when(marketHours.hoursIfKnown(eq("TQQQ"), any())).thenReturn(Optional.of(TradingHours.of(details)));
  }

  private Optional<String> refusal(Instant now, Action action, double held, boolean outsideRth) {
    when(marketHours.now()).thenReturn(now);
    Position position = Position.builder().symbol("TQQQ").quantity(held).build();
    return service.marketClosedRefusal(kalman, "TQQQ", action, position, outsideRth);
  }

  @Test
  void anEntryInRegularHoursGoesOut() {
    assertThat(refusal(REGULAR, Action.BUY, 0, false)).isEmpty();
  }

  @Test
  void anEntryWhileTheMarketIsClosedIsRefusedWithTheNextOpen() {
    assertThat(refusal(PRE_MARKET, Action.BUY, 0, false)).hasValueSatisfying(reason -> assertThat(reason)
        .contains("BUY TQQQ (kalman_trend) not sent: the market is closed")
        .contains("opens Wed 30 Dec 09:30"));
    assertThat(refusal(OVERNIGHT, Action.SELL, 0, true)).isPresent();
  }

  @Test
  void anExitIsNeverRefused() {
    assertThat(refusal(OVERNIGHT, Action.SELL, 186, false)).isEmpty();
    assertThat(refusal(OVERNIGHT, Action.BUY, -186, false)).isEmpty();
  }

  @Test
  void extendedHoursAllowOnlyALimitEntryThatAsksForThem() {
    assertThat(refusal(PRE_MARKET, Action.SELL, 0, true)).isEmpty(); // SELL is LMT for this strategy
    assertThat(refusal(PRE_MARKET, Action.BUY, 0, true)).hasValueSatisfying(reason ->
        assertThat(reason).contains("only limit orders fill").contains("uses MKT for BUY"));
    assertThat(refusal(PRE_MARKET, Action.SELL, 0, false)).isPresent(); // not asked for
  }

  @Test
  void withoutTheHoursTheEntryIsLetThrough() {
    when(marketHours.hoursIfKnown(eq("TQQQ"), any())).thenReturn(Optional.empty());

    assertThat(refusal(OVERNIGHT, Action.BUY, 0, false)).isEmpty();
  }

  @Test
  void aSignalForTheSideAlreadyHeldIsIgnoredAndTheOppositeSideIsNot() {
    Position shortMull = Position.builder().symbol("MULL").quantity(-12254d).build();
    StrategyEntity kama = StrategyEntity.builder().name("kama_trend").build();

    assertThat(StrategyService.alreadyHeld(Action.SELL, "MULL", shortMull, kama)).hasValue(
        "Already short 12254 MULL: SELL from kama_trend ignored (it would add to the position)");
    assertThat(StrategyService.alreadyHeld(Action.BUY, "MULL", shortMull, kama)).isEmpty(); // closes it
    assertThat(StrategyService.alreadyHeld(Action.SELL, "MULL", null, kama)).isEmpty(); // opens one
    assertThat(StrategyService.alreadyHeld(Action.BUY, "MULL",
        Position.builder().symbol("MULL").quantity(5d).build(), kama)).hasValueSatisfying(r ->
        assertThat(r).startsWith("Already long 5 MULL"));
  }
}
