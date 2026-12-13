package com.quant.finance.execution.marketdata;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class IbPacerTest {

  /** A clock the pacer's sleeps move forward. */
  private static final class FakeClock extends Clock {
    Instant now = Instant.parse("2026-12-07T15:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void waitsUntilTheOldestRequestLeavesTheWindow() throws InterruptedException {
    FakeClock clock = new FakeClock();
    List<Long> sleeps = new ArrayList<>();
    IbPacer pacer = new IbPacer(2, Duration.ofSeconds(10), clock, millis -> {
      sleeps.add(millis);
      clock.now = clock.now.plusMillis(millis);
    });

    pacer.acquire();
    clock.now = clock.now.plusSeconds(3);
    pacer.acquire();
    pacer.acquire(); // third in the window: waits until the first is 10s old

    assertThat(sleeps).hasSize(1);
    assertThat(sleeps.get(0)).isBetween(7_000L, 7_001L);
  }
}
