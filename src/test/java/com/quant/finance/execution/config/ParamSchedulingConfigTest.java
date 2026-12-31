package com.quant.finance.execution.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.support.SimpleTriggerContext;

class ParamSchedulingConfigTest {

  private static final Instant START = Instant.parse("2026-12-31T18:00:00Z");

  /** A clock the test moves. */
  private static final class TestClock extends Clock {
    Instant now = START;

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

  private final TestClock clock = new TestClock();
  private final AtomicInteger runs = new AtomicInteger();
  private final AtomicReference<Duration> interval = new AtomicReference<>(Duration.ofMinutes(10));
  private final ParamSchedulingConfig.ParamJob job =
      new ParamSchedulingConfig.ParamJob(runs::incrementAndGet, Duration.ofSeconds(45), interval::get, clock);

  private void at(int secondsAfterStart) {
    clock.now = START.plusSeconds(secondsAfterStart);
    job.run();
  }

  @Test
  void itRunsAfterTheFirstDelayThenTheIntervalAfterEachRun() {
    at(30);
    assertThat(runs).hasValue(0);
    at(45);
    assertThat(runs).hasValue(1);
    at(300);
    assertThat(runs).hasValue(1);
    at(645);
    assertThat(runs).hasValue(2);
  }

  @Test
  void aShorterIntervalAppliesAtOnceNotAfterTheLongWaitAlreadyStarted() {
    at(45);
    interval.set(Duration.ofSeconds(10));
    at(56);
    assertThat(runs).hasValue(2);
  }

  @Test
  void itWakesAtLeastEverySecondAndExactlyWhenDue() {
    SimpleTriggerContext context = new SimpleTriggerContext(clock);
    assertThat(job.nextExecution(context)).isEqualTo(START.plusSeconds(1));
    clock.now = START.plusMillis(44_500);
    assertThat(job.nextExecution(context)).isEqualTo(START.plusSeconds(45));
    clock.now = START.plusSeconds(50);
    assertThat(job.nextExecution(context)).isEqualTo(START.plusSeconds(50));
  }
}
