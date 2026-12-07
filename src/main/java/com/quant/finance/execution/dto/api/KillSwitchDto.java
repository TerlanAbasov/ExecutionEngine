package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.entity.KillSwitchEntity;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;

/** blockingNow: active and (if scheduled) inside its window, i.e. orders in its scope are refused right now. */
public record KillSwitchDto(Integer id, String scope, String scopeValue, boolean active, boolean blockingNow,
                            String reason, String reasonDetail, String triggerAction, BigDecimal maxDailyLoss,
                            Integer maxOrderCount, Integer maxErrorCount, Integer orderWindowMinutes,
                            LocalTime scheduledStart, LocalTime scheduledEnd, LocalDateTime activatedAt,
                            String activatedBy, LocalDateTime deactivatedAt, String deactivatedBy,
                            LocalDateTime createdAt, LocalDateTime updatedAt) {

  public static KillSwitchDto of(KillSwitchEntity k, boolean blockingNow) {
    return new KillSwitchDto(k.getId(), k.getScope().name(), k.getScopeValue(), k.isActive(), blockingNow,
        k.getReason() != null ? k.getReason().name() : null, k.getReasonDetail(), k.getTriggerAction().name(),
        k.getMaxDailyLoss(), k.getMaxOrderCount(), k.getMaxErrorCount(), k.getOrderWindowMinutes(),
        k.getScheduledStart(), k.getScheduledEnd(), k.getActivatedAt(), k.getActivatedBy(), k.getDeactivatedAt(),
        k.getDeactivatedBy(), k.getCreatedAt(), k.getUpdatedAt());
  }
}
