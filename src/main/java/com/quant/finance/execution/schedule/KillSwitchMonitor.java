package com.quant.finance.execution.schedule;

import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.KillSwitchEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.enums.KillSwitchReason;
import com.quant.finance.execution.enums.KillSwitchScope;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.ExecutionRepository;
import com.quant.finance.execution.repository.KillSwitchRepository;
import com.quant.finance.execution.repository.OrderRepository;
import com.quant.finance.execution.security.UserLoggingFilter;
import com.quant.finance.execution.service.KillSwitchService;
import com.quant.finance.execution.service.PositionService;
import jakarta.persistence.criteria.JoinType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Trips kill switches whose limits are exceeded. Checked for every inactive switch that has a limit:
 * <ul>
 *   <li>maxOrderCount: entry orders placed in scope within orderWindowMinutes (default 60)</li>
 *   <li>maxErrorCount: orders in scope that got a broker error within the window</li>
 *   <li>maxDailyLoss: today's realized PnL in scope plus open unrealized PnL (GLOBAL/SYMBOL; per-strategy unrealized
 *       isn't known, so a STRATEGY switch counts realized only)</li>
 * </ul>
 * Counting starts after the switch's last deactivation, and a switch deactivated today isn't tripped by the daily
 * loss again until tomorrow, so an operator's "deactivate" sticks.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KillSwitchMonitor {

  static final String SYSTEM_USER = "system";
  private static final int DEFAULT_WINDOW_MINUTES = 60;

  private final KillSwitchRepository killSwitchRepository;
  private final OrderRepository orderRepository;
  private final ExecutionRepository executionRepository;
  private final PositionService positionService;
  private final KillSwitchService killSwitchService;

  @Scheduled(fixedDelayString = "${application.params.killSwitchCheckDelay:30000}")
  public void checkLimits() {
    try (MDC.MDCCloseable ignored = MDC.putCloseable(UserLoggingFilter.MDC_KEY, SYSTEM_USER)) {
      for (KillSwitchEntity killSwitch : killSwitchRepository.findAll()) {
        if (killSwitch.isActive() || !hasLimits(killSwitch)) {
          continue;
        }
        try {
          check(killSwitch);
        } catch (Exception e) {
          log.error("Kill switch id={} limit check failed", killSwitch.getId(), e);
        }
      }
    }
  }

  private void check(KillSwitchEntity killSwitch) {
    LocalDateTime now = LocalDateTime.now();
    int window = killSwitch.getOrderWindowMinutes() != null
        ? killSwitch.getOrderWindowMinutes() : DEFAULT_WINDOW_MINUTES;
    LocalDateTime since = later(now.minusMinutes(window), killSwitch.getDeactivatedAt());

    if (killSwitch.getMaxOrderCount() != null) {
      long entries = orderRepository.count(orderScope(killSwitch)
          .and((r, q, cb) -> cb.isNull(r.get("parentOrderId")))
          .and((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("createdAt"), since)));
      if (entries >= killSwitch.getMaxOrderCount()) {
        trip(killSwitch, KillSwitchReason.MAX_ORDERS, String.format(
            "%d entry orders in the last %d min (limit %d)", entries, window, killSwitch.getMaxOrderCount()));
        return;
      }
    }

    if (killSwitch.getMaxErrorCount() != null) {
      long errors = orderRepository.count(orderScope(killSwitch)
          .and((r, q, cb) -> cb.isNotNull(r.get("errorMessage")))
          .and((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("updatedAt"), since)));
      if (errors >= killSwitch.getMaxErrorCount()) {
        trip(killSwitch, KillSwitchReason.ERROR_THRESHOLD, String.format(
            "%d orders with broker errors in the last %d min (limit %d)", errors, window,
            killSwitch.getMaxErrorCount()));
        return;
      }
    }

    LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
    boolean deactivatedToday = killSwitch.getDeactivatedAt() != null
        && !killSwitch.getDeactivatedAt().isBefore(startOfDay);
    if (killSwitch.getMaxDailyLoss() != null && !deactivatedToday) {
      BigDecimal realized = executionRepository.findAll(executionScope(killSwitch)
              .and((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("createdAt"), startOfDay)))
          .stream()
          .map(ExecutionEntity::getRealizedPnl)
          .filter(java.util.Objects::nonNull)
          .reduce(BigDecimal.ZERO, BigDecimal::add);
      BigDecimal unrealized = openUnrealized(killSwitch);
      BigDecimal pnl = realized.add(unrealized);
      if (pnl.negate().compareTo(killSwitch.getMaxDailyLoss()) >= 0) {
        trip(killSwitch, KillSwitchReason.MAX_LOSS, String.format(
            "Today's PnL %s (realized %s, unrealized %s) breached the max daily loss %s",
            pnl, realized, unrealized, killSwitch.getMaxDailyLoss()));
      }
    }
  }

  private void trip(KillSwitchEntity killSwitch, KillSwitchReason reason, String detail) {
    log.warn("Kill switch id={} ({} {}) tripped: {}", killSwitch.getId(), killSwitch.getScope(),
        killSwitch.getScopeValue(), detail);
    killSwitchService.activate(killSwitch.getId(), reason, detail, SYSTEM_USER);
  }

  private BigDecimal openUnrealized(KillSwitchEntity killSwitch) {
    if (killSwitch.getScope() == KillSwitchScope.STRATEGY) {
      return BigDecimal.ZERO;
    }
    BigDecimal sum = BigDecimal.ZERO;
    for (Position position : positionService.getAll()) {
      boolean inScope = killSwitch.getScope() == KillSwitchScope.GLOBAL
          || position.getSymbol().equalsIgnoreCase(killSwitch.getScopeValue());
      if (inScope && position.getUnrealizedPnl() != null) {
        sum = sum.add(BigDecimal.valueOf(position.getUnrealizedPnl()));
      }
    }
    return sum;
  }

  private static Specification<OrderEntity> orderScope(KillSwitchEntity killSwitch) {
    return switch (killSwitch.getScope()) {
      case GLOBAL -> Specification.unrestricted();
      case SYMBOL -> (r, q, cb) -> cb.equal(cb.upper(r.get("symbol")), killSwitch.getScopeValue().toUpperCase(Locale.ROOT));
      case STRATEGY -> (r, q, cb) -> cb.equal(r.join("strategy", JoinType.LEFT).get("name"),
          killSwitch.getScopeValue());
    };
  }

  private static Specification<ExecutionEntity> executionScope(KillSwitchEntity killSwitch) {
    return switch (killSwitch.getScope()) {
      case GLOBAL -> Specification.unrestricted();
      case SYMBOL -> (r, q, cb) -> cb.equal(cb.upper(r.get("order").get("symbol")),
          killSwitch.getScopeValue().toUpperCase(Locale.ROOT));
      case STRATEGY -> (r, q, cb) -> cb.equal(r.join("order").join("strategy", JoinType.LEFT).get("name"),
          killSwitch.getScopeValue());
    };
  }

  private static boolean hasLimits(KillSwitchEntity k) {
    return k.getMaxOrderCount() != null || k.getMaxErrorCount() != null || k.getMaxDailyLoss() != null;
  }

  private static LocalDateTime later(LocalDateTime a, LocalDateTime b) {
    return b != null && b.isAfter(a) ? b : a;
  }
}
