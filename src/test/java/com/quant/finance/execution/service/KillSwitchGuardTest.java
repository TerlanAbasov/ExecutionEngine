package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.entity.KillSwitchEntity;
import com.quant.finance.execution.enums.KillSwitchReason;
import com.quant.finance.execution.enums.KillSwitchScope;
import com.quant.finance.execution.repository.KillSwitchRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class KillSwitchGuardTest {

  @Test
  void globalSwitchBlocksEverything() {
    KillSwitchGuard guard = guardWith(active(KillSwitchScope.GLOBAL, null), "12:00:00");

    assertThat(guard.blockingReason("any", "AAPL")).hasValueSatisfying(r -> assertThat(r).contains("Global"));
  }

  @Test
  void symbolAndStrategySwitchesOnlyBlockTheirScope() {
    KillSwitchGuard guard = guardWith(active(KillSwitchScope.SYMBOL, "AAPL"), "12:00:00");

    assertThat(guard.blockingReason("trend", "aapl")).isPresent();
    assertThat(guard.blockingReason("trend", "MSFT")).isEmpty();

    guard = guardWith(active(KillSwitchScope.STRATEGY, "trend"), "12:00:00");
    assertThat(guard.blockingReason("Trend", "MSFT")).isPresent();
    assertThat(guard.blockingReason("mean-revert", "MSFT")).isEmpty();
  }

  @Test
  void inactiveSwitchBlocksNothing() {
    KillSwitchEntity off = active(KillSwitchScope.GLOBAL, null);
    off.setActive(false);

    assertThat(KillSwitchGuard.isBlockingAt(off, LocalTime.NOON)).isFalse();
  }

  @Test
  void scheduleWindowIsRespectedIncludingOvernight() {
    KillSwitchEntity day = active(KillSwitchScope.GLOBAL, null);
    day.setScheduledStart(LocalTime.of(9, 0));
    day.setScheduledEnd(LocalTime.of(10, 0));
    assertThat(KillSwitchGuard.isBlockingAt(day, LocalTime.of(9, 30))).isTrue();
    assertThat(KillSwitchGuard.isBlockingAt(day, LocalTime.of(10, 0))).isFalse();

    KillSwitchEntity night = active(KillSwitchScope.GLOBAL, null);
    night.setScheduledStart(LocalTime.of(22, 0));
    night.setScheduledEnd(LocalTime.of(6, 0));
    assertThat(KillSwitchGuard.isBlockingAt(night, LocalTime.of(23, 0))).isTrue();
    assertThat(KillSwitchGuard.isBlockingAt(night, LocalTime.of(5, 59))).isTrue();
    assertThat(KillSwitchGuard.isBlockingAt(night, LocalTime.NOON)).isFalse();
  }

  private static KillSwitchGuard guardWith(KillSwitchEntity killSwitch, String time) {
    KillSwitchRepository repository = mock(KillSwitchRepository.class);
    when(repository.findAllByActiveTrue()).thenReturn(List.of(killSwitch));
    Clock clock = Clock.fixed(Instant.parse("2026-12-07T" + time + "Z"), ZoneOffset.UTC);
    return new KillSwitchGuard(repository, clock);
  }

  private static KillSwitchEntity active(KillSwitchScope scope, String value) {
    return KillSwitchEntity.builder().scope(scope).scopeValue(value).active(true)
        .reason(KillSwitchReason.MANUAL).activatedBy("admin").build();
  }
}
