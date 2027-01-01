package com.quant.finance.execution.marketdata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.ContractDetails;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.service.ContractService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MarketHoursServiceTest {

  /** Wednesday 30 Dec 2026, 10:00 New York. */
  private static final Instant WEDNESDAY_TEN = Instant.parse("2026-12-30T15:00:00Z");

  private final ContractService contracts = mock(ContractService.class);
  private final IBClient ib = mock(IBClient.class);
  private final CompletableFuture<ContractDetails> answer = new CompletableFuture<>();
  private Instant now = WEDNESDAY_TEN;
  private MarketHoursService service;

  private final Clock clock = new Clock() {
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  };

  /** IB's calendar: a normal Wednesday, Thursday 31 Dec closing at 13:00, New Year's Day closed, Monday 4 Jan. */
  private static ContractDetails spy() {
    ContractDetails details = new ContractDetails();
    details.timeZoneId("US/Eastern");
    details.liquidHours("20261230:0930-20261230:1600;20261231:0930-20261231:1300;20270101:CLOSED;"
        + "20270104:0930-20270104:1600");
    details.tradingHours("20261230:0400-20261230:2000;20261231:0400-20261231:1700;20270101:CLOSED;"
        + "20270104:0400-20270104:2000");
    return details;
  }

  private static Instant ny(String dateTime) {
    return java.time.LocalDateTime.parse(dateTime).atZone(TradingHours.NEW_YORK).toInstant();
  }

  @BeforeEach
  void setUp() {
    when(ib.isConnected()).thenReturn(true);
    when(contracts.requestContract("SPY", "STK")).thenReturn(answer);
    service = new MarketHoursService(contracts, ib, clock);
  }

  @Test
  void untilIbAnswersItIsWeekdaysNineThirtyToFourAndItNeverWaits() {
    assertThat(service.regularSessionOpen(ny("2027-01-01T10:00"))).isTrue(); // holiday unknown yet
    assertThat(service.regularSessionOpen(ny("2027-01-02T10:00"))).isFalse(); // Saturday
    verify(contracts, times(1)).requestContract("SPY", "STK"); // one background request, not one per call
  }

  @Test
  void withIbsCalendarHolidaysAndEarlyClosesAreClosed() {
    service.regularSessionOpen(WEDNESDAY_TEN);
    answer.complete(spy());

    assertThat(service.regularSessionOpen(ny("2026-12-30T10:00"))).isTrue();
    assertThat(service.regularSessionOpen(ny("2026-12-31T12:59"))).isTrue();
    assertThat(service.regularSessionOpen(ny("2026-12-31T13:30"))).isFalse(); // the early close
    assertThat(service.regularSessionOpen(ny("2027-01-01T10:00"))).isFalse(); // New Year's Day
    assertThat(service.regularSessionOpen(ny("2027-01-04T09:29"))).isFalse();
    assertThat(service.regularSessionOpen(ny("2027-01-04T09:30"))).isTrue();
    // past what IB listed: the weekday rule again
    assertThat(service.regularSessionOpen(ny("2027-01-20T10:00"))).isTrue();
  }

  @Test
  void aFailedRequestIsRetriedAfterAMinuteAndAnOldCalendarIsRenewed() {
    service.regularSessionOpen(WEDNESDAY_TEN);
    answer.completeExceptionally(new IllegalStateException("IB said no"));
    now = now.plusSeconds(30);
    service.regularSessionOpen(now);
    verify(contracts, times(1)).requestContract("SPY", "STK");

    CompletableFuture<ContractDetails> second = CompletableFuture.completedFuture(spy());
    when(contracts.requestContract("SPY", "STK")).thenReturn(second);
    now = now.plus(MarketHoursService.RETRY);
    service.regularSessionOpen(now);
    verify(contracts, times(2)).requestContract("SPY", "STK");
    assertThat(service.regularSessionOpen(ny("2027-01-01T10:00"))).isFalse();

    now = now.plus(MarketHoursService.KEEP).plus(Duration.ofSeconds(1));
    service.regularSessionOpen(now);
    verify(contracts, times(3)).requestContract("SPY", "STK");
  }
}
