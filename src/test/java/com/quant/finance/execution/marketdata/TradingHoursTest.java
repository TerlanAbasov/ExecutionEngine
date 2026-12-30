package com.quant.finance.execution.marketdata;

import static org.assertj.core.api.Assertions.assertThat;

import com.ib.client.ContractDetails;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class TradingHoursTest {

  /** TQQQ as IB describes it around new year: a half day on the 31st would show as an earlier close. */
  private static TradingHours tqqq() {
    ContractDetails details = new ContractDetails();
    details.timeZoneId("US/Eastern");
    details.liquidHours("20261230:0930-20261230:1600;20261231:0930-20261231:1600;20270101:CLOSED;"
        + "20270104:0930-20270104:1600");
    details.tradingHours("20261230:0400-20261230:2000;20261231:0400-20261231:2000;20270101:CLOSED;"
        + "20270104:0400-20270104:2000");
    return TradingHours.of(details);
  }

  @Test
  void theRegularSessionIsOpenOnlyFromTheOpenToTheClose() {
    TradingHours hours = tqqq();

    assertThat(hours.regularOpen(Instant.parse("2026-12-30T14:29:59Z"))).isFalse(); // 09:29:59 New York
    assertThat(hours.regularOpen(Instant.parse("2026-12-30T14:30:00Z"))).isTrue();
    assertThat(hours.regularOpen(Instant.parse("2026-12-30T20:59:59Z"))).isTrue();
    assertThat(hours.regularOpen(Instant.parse("2026-12-30T21:00:00Z"))).isFalse(); // 16:00
  }

  @Test
  void preMarketAndAfterHoursAreExtendedButNotRegular() {
    TradingHours hours = tqqq();
    Instant preMarket = Instant.parse("2026-12-30T11:29:00Z"); // 06:29 New York, when the TQQQ buy was queued

    assertThat(hours.regularOpen(preMarket)).isFalse();
    assertThat(hours.extendedOpen(preMarket)).isTrue();
    assertThat(hours.extendedOpen(Instant.parse("2026-12-31T04:15:00Z"))).isFalse(); // 23:15, overnight
  }

  @Test
  void aHolidayHasNoSessionAndTheNextOpenSkipsIt() {
    TradingHours hours = tqqq();
    Instant newYearsDay = Instant.parse("2027-01-01T16:00:00Z");

    assertThat(hours.regularOpen(newYearsDay)).isFalse();
    assertThat(hours.extendedOpen(newYearsDay)).isFalse();
    assertThat(hours.currentOrNextRegular(newYearsDay).orElseThrow().start())
        .isEqualTo(Instant.parse("2027-01-04T14:30:00Z"));
  }

  @Test
  void theOlderFormatWithTimesOnlyIsReadToo() {
    var sessions = TradingHours.parse("20261230:0930-1600;20261231:CLOSED", ZoneId.of("America/New_York"));

    assertThat(sessions).singleElement().satisfies(s -> {
      assertThat(s.start()).isEqualTo(Instant.parse("2026-12-30T14:30:00Z"));
      assertThat(s.end()).isEqualTo(Instant.parse("2026-12-30T21:00:00Z"));
    });
  }

  @Test
  void anUnknownZoneFallsBackToNewYorkAndJunkIsSkipped() {
    assertThat(TradingHours.zone("Mars/Olympus")).isEqualTo(TradingHours.NEW_YORK);
    assertThat(TradingHours.parse("garbage;20261230:0930-20261230:1600", TradingHours.NEW_YORK)).hasSize(1);
    assertThat(TradingHours.parse(null, TradingHours.NEW_YORK)).isEmpty();
  }
}
