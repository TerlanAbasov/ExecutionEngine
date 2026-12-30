package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.entity.EndOfDayCloseEntity;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * The end-of-day close setting. closeAt: when today's (or the next trading day's) positions are closed, i.e. the regular
 * close from IB less minutesBeforeClose (null when IB's hours are unknown); regularCloseAt: that session's close.
 * lastRunDate: the New York trading day positions were last closed on.
 */
public record EndOfDayCloseDto(boolean enabled, int minutesBeforeClose, Instant closeAt, Instant regularCloseAt,
                               LocalDate lastRunDate, String updatedBy, LocalDateTime updatedAt) {

  public static EndOfDayCloseDto of(EndOfDayCloseEntity e, Instant closeAt, Instant regularCloseAt) {
    return new EndOfDayCloseDto(e.isEnabled(), e.getMinutesBeforeClose(), closeAt, regularCloseAt, e.getLastRunDate(),
        e.getUpdatedBy(), e.getUpdatedAt());
  }
}
