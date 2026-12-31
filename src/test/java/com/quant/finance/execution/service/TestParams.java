package com.quant.finance.execution.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.config.ExecutionParam;
import com.quant.finance.execution.entity.AppParamEntity;
import com.quant.finance.execution.repository.AppParamRepository;
import java.util.List;
import java.util.Map;
import org.springframework.mock.env.MockEnvironment;

/** A real {@link AppParamService} whose app_param rows are {@code values}; everything else has its default. */
public final class TestParams {

  private TestParams() {
  }

  public static AppParamService with(Map<ExecutionParam, String> values) {
    AppParamRepository repository = mock(AppParamRepository.class);
    when(repository.findByScope(AppParamService.SCOPE)).thenReturn(values.entrySet().stream().map(e -> {
      AppParamEntity row = new AppParamEntity();
      row.setScope(AppParamService.SCOPE);
      row.setParamKey(e.getKey().key());
      row.setParamValue(e.getValue());
      return row;
    }).toList());
    return new AppParamService(repository, new MockEnvironment());
  }

  public static AppParamService defaults() {
    return with(Map.of());
  }

  static List<ExecutionParam> all() {
    return List.of(ExecutionParam.values());
  }
}
