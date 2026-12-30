package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.ContractDetails;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.dto.api.EndOfDayCloseRequest;
import com.quant.finance.execution.entity.EndOfDayCloseEntity;
import com.quant.finance.execution.marketdata.MarketHoursService;
import com.quant.finance.execution.marketdata.TradingHours;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.EndOfDayCloseRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class EndOfDayCloseServiceTest {

  private static final LocalDate WED = LocalDate.of(2026, 12, 30);

  private EndOfDayCloseRepository repository;
  private MarketHoursService marketHours;
  private PositionService positions;
  private PositionCloseService closer;
  private NotificationService notifications;
  private IBClient ib;
  private EndOfDayCloseService service;
  private final EndOfDayCloseEntity setting = new EndOfDayCloseEntity();

  private static Instant ny(LocalDate day, int hour, int minute) {
    return day.atTime(hour, minute).atZone(TradingHours.NEW_YORK).toInstant();
  }

  /** IB's calendar: Wednesday 09:30–16:00, Thursday 31 Dec a half day to 13:00. */
  private static TradingHours hours() {
    ContractDetails details = new ContractDetails();
    details.timeZoneId("US/Eastern");
    details.liquidHours("20261230:0930-20261230:1600;20261231:0930-20261231:1300;20270101:CLOSED");
    details.tradingHours("20261230:0400-20261230:2000;20261231:0400-20261231:1700;20270101:CLOSED");
    return TradingHours.of(details);
  }

  @BeforeEach
  void setUp() {
    repository = mock(EndOfDayCloseRepository.class);
    marketHours = mock(MarketHoursService.class);
    positions = mock(PositionService.class);
    closer = mock(PositionCloseService.class);
    notifications = mock(NotificationService.class);
    ib = mock(IBClient.class);
    when(ib.isConnected()).thenReturn(true);
    setting.setEnabled(true);
    setting.setMinutesBeforeClose(5);
    when(repository.findById(1)).thenReturn(Optional.of(setting));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    when(marketHours.hoursIfKnown(eq("SPY"), any())).thenReturn(Optional.of(hours()));
    when(positions.getAll()).thenReturn(List.of(
        Position.builder().symbol("MULL").quantity(-12254d).securityType("STK").build(),
        Position.builder().symbol("TQQQ").quantity(-185d).securityType("STK").build(),
        Position.builder().symbol("AAOI").quantity(0d).securityType("STK").build(),
        Position.builder().symbol("ETH").quantity(0.00004158).securityType("CRYPTO").build()));
    when(closer.close(anyString(), anyString())).thenAnswer(call -> "Closing " + call.getArgument(0));
    service = new EndOfDayCloseService(repository, marketHours, positions, closer, notifications);
    ReflectionTestUtils.setField(service, "ibClient", ib);
  }

  @Test
  void beforeTheCloseOutTimeNothingIsClosed() {
    service.run(ny(WED, 15, 54));

    verify(closer, never()).close(anyString(), anyString());
  }

  @Test
  void atTheCloseOutTimeEveryOpenStockPositionIsClosedOnceThatDay() {
    service.run(ny(WED, 15, 55));
    service.run(ny(WED, 15, 56));

    verify(closer).close("MULL", EndOfDayCloseService.ACTOR);
    verify(closer).close("TQQQ", EndOfDayCloseService.ACTOR);
    verify(closer, never()).close(eq("AAOI"), anyString()); // flat
    verify(closer, never()).close(eq("ETH"), anyString()); // not a stock
    verify(closer, times(2)).close(anyString(), anyString());
    assertThat(setting.getLastRunDate()).isEqualTo(WED);
    verify(notifications).notify(contains("End-of-day close at 15:55 ET (regular close 16:00 ET)"));
  }

  @Test
  void aHalfDayClosesBeforeItsEarlierClose() {
    service.run(ny(WED.plusDays(1), 12, 56));

    verify(closer, times(2)).close(anyString(), anyString());
  }

  @Test
  void whenSwitchedOffNothingHappens() {
    setting.setEnabled(false);

    service.run(ny(WED, 15, 57));

    verify(closer, never()).close(anyString(), anyString());
    assertThat(service.entryRefusal("MULL", false)).isEmpty();
  }

  @Test
  void withoutIbItWarnsOnceAndRetriesUntilTheClose() {
    when(ib.isConnected()).thenReturn(false);

    service.run(ny(WED, 15, 55));
    service.run(ny(WED, 15, 56));

    verify(closer, never()).close(anyString(), anyString());
    verify(notifications, times(1)).notify(contains("IB is not connected"));
    assertThat(setting.getLastRunDate()).isNull();

    when(ib.isConnected()).thenReturn(true);
    service.run(ny(WED, 15, 57));
    verify(closer, times(2)).close(anyString(), anyString());
  }

  @Test
  void afterTheCloseOutNoEntryOpensUntilTheNextDayButExitsDo() {
    when(marketHours.now()).thenReturn(ny(WED, 15, 58));
    assertThat(service.entryRefusal("MULL", false)).hasValueSatisfying(reason ->
        assertThat(reason).contains("end-of-day close is on").contains("15:55 ET"));
    assertThat(service.entryRefusal("MULL", true)).isEmpty();

    when(marketHours.now()).thenReturn(ny(WED, 18, 0)); // after-hours the same day
    assertThat(service.entryRefusal("MULL", false)).isPresent();

    when(marketHours.now()).thenReturn(ny(WED, 15, 0));
    assertThat(service.entryRefusal("MULL", false)).isEmpty();

    when(marketHours.now()).thenReturn(ny(WED.plusDays(1), 9, 40)); // next day
    assertThat(service.entryRefusal("MULL", false)).isEmpty();
  }

  @Test
  void switchingItOnIsSavedWithTheUserAndAnnounced() {
    setting.setEnabled(false);
    when(marketHours.now()).thenReturn(ny(WED, 12, 0));

    var dto = service.update(new EndOfDayCloseRequest(true, 10), "admin");

    assertThat(dto.enabled()).isTrue();
    assertThat(dto.minutesBeforeClose()).isEqualTo(10);
    assertThat(dto.closeAt()).isEqualTo(ny(WED, 15, 50));
    assertThat(setting.getUpdatedBy()).isEqualTo("admin");
    verify(notifications).notify(contains("End-of-day close ON (by admin)"));
  }
}
