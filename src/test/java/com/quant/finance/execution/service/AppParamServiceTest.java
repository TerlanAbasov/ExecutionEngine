package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.config.ExecutionParam;
import com.quant.finance.execution.dto.api.AppParamDto;
import com.quant.finance.execution.entity.AppParamEntity;
import com.quant.finance.execution.repository.AppParamRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

class AppParamServiceTest {

  private final List<AppParamEntity> rows = new ArrayList<>();
  private AppParamRepository repository;
  private MockEnvironment environment;
  private NotificationService notifications;
  private AppParamService service;

  private static AppParamEntity row(String key, String value) {
    AppParamEntity row = new AppParamEntity();
    row.setScope(AppParamService.SCOPE);
    row.setParamKey(key);
    row.setParamValue(value);
    return row;
  }

  @BeforeEach
  void setUp() {
    repository = mock(AppParamRepository.class);
    when(repository.findByScope(AppParamService.SCOPE)).thenAnswer(call -> List.copyOf(rows));
    when(repository.findByScopeAndParamKey(any(), any())).thenAnswer(call -> rows.stream()
        .filter(r -> r.getParamKey().equals(call.getArgument(1))).findFirst());
    when(repository.save(any())).thenAnswer(call -> {
      AppParamEntity saved = call.getArgument(0);
      if (!rows.contains(saved)) {
        rows.add(saved);
      }
      return saved;
    });
    org.mockito.Mockito.doAnswer(call -> rows.remove(call.<AppParamEntity>getArgument(0)))
        .when(repository).delete(any());
    environment = new MockEnvironment();
    notifications = mock(NotificationService.class);
    service = new AppParamService(repository, environment);
    ReflectionTestUtils.setField(service, "notificationService", notifications);
  }

  @Test
  void withoutARowTheOldPropertyIsUsedAndWithoutThatTheBuiltInDefault() {
    environment.setProperty("application.params.positionSyncronizerDelay", "60000");

    assertThat(service.duration(ExecutionParam.POSITIONS_SYNC_INTERVAL)).isEqualTo(Duration.ofMinutes(1));
    assertThat(service.duration(ExecutionParam.STOP_TRAILER_CHECK_INTERVAL)).isEqualTo(Duration.ofSeconds(15));
    assertThat(service.bool(ExecutionParam.TELEGRAM_ENABLED)).isFalse();
  }

  @Test
  void aRowOverridesTheDefaultOnceRead() {
    rows.add(row("stopTrailer.checkInterval", "30s"));
    rows.add(row("no.such.key", "1"));
    rows.add(row("killSwitch.checkInterval", "1ms")); // out of range: the default stays

    service.refresh();

    assertThat(service.duration(ExecutionParam.STOP_TRAILER_CHECK_INTERVAL)).isEqualTo(Duration.ofSeconds(30));
    assertThat(service.duration(ExecutionParam.KILL_SWITCH_CHECK_INTERVAL)).isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  void settingSavesTheCheckedValueWithTheUserAndAppliesAtOnce() {
    AppParamDto dto = service.set("stopTrailer.checkInterval", "20 s", "admin");

    assertThat(dto.value()).isEqualTo("20s");
    assertThat(dto.defaultValue()).isEqualTo("15s");
    assertThat(dto.overridden()).isTrue();
    assertThat(rows).singleElement().satisfies(r -> {
      assertThat(r.getParamValue()).isEqualTo("20s");
      assertThat(r.getUpdatedBy()).isEqualTo("admin");
      assertThat(r.getScope()).isEqualTo("EXECUTION");
    });
    assertThat(service.duration(ExecutionParam.STOP_TRAILER_CHECK_INTERVAL)).isEqualTo(Duration.ofSeconds(20));
    verify(notifications).notify(contains("stopTrailer.checkInterval changed by admin: 15s → 20s"));
  }

  @Test
  void aBadValueOrUnknownKeyIsRefusedAndNothingIsSaved() {
    assertThatThrownBy(() -> service.set("stopTrailer.checkInterval", "1s", "admin"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.set("ib.accountId", "U123", "admin"))
        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Parameter ib.accountId not found");
    verify(repository, never()).save(any());
  }

  @Test
  void resetRemovesTheRowSoTheDefaultAppliesAgain() {
    service.set("telegram.enabled", "true", "admin");

    AppParamDto dto = service.reset("telegram.enabled", "admin");

    assertThat(rows).isEmpty();
    assertThat(dto.value()).isEqualTo("false");
    assertThat(dto.overridden()).isFalse();
  }

  @Test
  void whenTheTableCantBeReadTheValuesInUseStay() {
    rows.add(row("positions.syncInterval", "2m"));
    service.refresh();
    when(repository.findByScope(any())).thenThrow(new DataAccessResourceFailureException("relation does not exist"));

    service.refresh();

    assertThat(service.duration(ExecutionParam.POSITIONS_SYNC_INTERVAL)).isEqualTo(Duration.ofMinutes(2));
    assertThat(Optional.of(service.list())).hasValueSatisfying(l -> assertThat(l).hasSize(14));
  }
}
