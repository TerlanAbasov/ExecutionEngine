package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.OrderType;
import com.quant.finance.execution.dto.api.StrategyDto;
import com.quant.finance.execution.dto.api.StrategyRequest;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.PositionType;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.StrategyType;
import com.quant.finance.execution.enums.TakeProfitMode;
import com.quant.finance.execution.repository.ExecutionRepository;
import com.quant.finance.execution.repository.OrderRepository;
import com.quant.finance.execution.repository.StrategyRepository;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class StrategyAdminServiceProtectionTest {

  private StrategyRepository repository;
  private StrategyAdminService service;

  @BeforeEach
  void setUp() {
    repository = mock(StrategyRepository.class);
    service = new StrategyAdminService(repository, mock(OrderRepository.class), mock(ExecutionRepository.class),
        mock(NotificationService.class));
    when(repository.findByName(any())).thenReturn(Optional.empty());
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
  }

  private static StrategyRequest request(String stopLoss, StopMode stop, String trail, String activation,
                                         TakeProfitMode takeProfit, String lockIn) {
    return new StrategyRequest("kalman", StrategyType.values()[0], PositionType.LONG_SHORT, OrderType.MKT,
        new BigDecimal("1.005"), OrderType.MKT, new BigDecimal("0.995"), new BigDecimal("1000"),
        new BigDecimal("10"), new BigDecimal(stopLoss), null, stop,
        trail == null ? null : new BigDecimal(trail), activation == null ? null : new BigDecimal(activation),
        takeProfit, lockIn == null ? null : new BigDecimal(lockIn));
  }

  @Test
  void decimalPercentagesAndTheModesAreSaved() {
    StrategyDto saved = service.create(request("1.5", StopMode.TRAILING, "0.75", null, TakeProfitMode.NONE, null),
        "admin");

    assertThat(saved.stopLossPercentage()).isEqualByComparingTo("1.5");
    assertThat(saved.stopMode()).isEqualTo("TRAILING");
    assertThat(saved.trailingStopPercentage()).isEqualByComparingTo("0.75");
    assertThat(saved.takeProfitMode()).isEqualTo("NONE");
  }

  @Test
  void omittedModesMeanFixed() {
    StrategyDto saved = service.create(request("1", null, null, null, null, null), "admin");

    assertThat(saved.stopMode()).isEqualTo("FIXED");
    assertThat(saved.takeProfitMode()).isEqualTo("FIXED");
  }

  @Test
  void aCombinationThatCantProtectAnEntryIsABadRequestAndNothingIsSaved() {
    assertThatThrownBy(() -> service.create(
        request("1", StopMode.TRAILING, "1", null, TakeProfitMode.TRAIL_AFTER_TARGET, "0.5"), "admin"))
        .isInstanceOfSatisfying(ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    assertThatThrownBy(() -> service.create(
        request("1", StopMode.FIXED_THEN_TRAIL, "1", null, TakeProfitMode.FIXED, null), "admin"))
        .isInstanceOf(ResponseStatusException.class);
    verify(repository, never()).save(any(StrategyEntity.class));
  }
}
