package com.quant.finance.execution.model;

import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A row of app_param (one parameter override); read and written by {@link com.quant.finance.execution.repository.AppParamStore}. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AppParamRow {
  private String scope;
  private String paramKey;
  private String paramValue;
  private String description;
  private String updatedBy;
  private LocalDateTime updatedAt;
}
