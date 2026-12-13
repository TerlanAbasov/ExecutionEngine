package com.quant.finance.execution.service;

import com.quant.finance.execution.entity.KillSwitchEntity;
import com.quant.finance.execution.enums.KillSwitchScope;
import com.quant.finance.execution.repository.KillSwitchRepository;
import java.time.Clock;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Answers "may an order go out for this strategy and symbol?" from the active kill switches. Read-only. */
@Service
public class KillSwitchGuard {

  private final KillSwitchRepository repository;
  private final Clock clock;

  @Autowired
  public KillSwitchGuard(KillSwitchRepository repository) {
    this(repository, Clock.systemDefaultZone());
  }

  KillSwitchGuard(KillSwitchRepository repository, Clock clock) {
    this.repository = repository;
    this.clock = clock;
  }

  /** Why an order for this strategy/symbol is blocked right now, or empty when no active switch covers it. */
  public Optional<String> blockingReason(String strategyName, String symbol) {
    LocalTime now = LocalTime.now(clock);
    for (KillSwitchEntity killSwitch : repository.findAllByActiveTrue()) {
      if (isBlockingAt(killSwitch, now) && covers(killSwitch, strategyName, symbol)) {
        return Optional.of(describe(killSwitch));
      }
    }
    return Optional.empty();
  }

  /** The active switches that block right now (an active switch outside its schedule window does not). */
  public List<KillSwitchEntity> blockingNow() {
    LocalTime now = LocalTime.now(clock);
    return repository.findAllByActiveTrue().stream().filter(k -> isBlockingAt(k, now)).toList();
  }

  public boolean isBlockingNow(KillSwitchEntity killSwitch) {
    return isBlockingAt(killSwitch, LocalTime.now(clock));
  }

  static boolean covers(KillSwitchEntity killSwitch, String strategyName, String symbol) {
    return switch (killSwitch.getScope()) {
      case GLOBAL -> true;
      case STRATEGY -> killSwitch.getScopeValue() != null && killSwitch.getScopeValue().equalsIgnoreCase(strategyName);
      case SYMBOL -> killSwitch.getScopeValue() != null && killSwitch.getScopeValue().equalsIgnoreCase(symbol);
    };
  }

  /** Active and, when it has a schedule, inside its window. The window may wrap midnight (e.g. 22:00-06:00). */
  static boolean isBlockingAt(KillSwitchEntity killSwitch, LocalTime now) {
    if (!killSwitch.isActive()) {
      return false;
    }
    LocalTime start = killSwitch.getScheduledStart();
    LocalTime end = killSwitch.getScheduledEnd();
    if (start == null || end == null) {
      return true;
    }
    if (!start.isAfter(end)) {
      return !now.isBefore(start) && now.isBefore(end);
    }
    return !now.isBefore(start) || now.isBefore(end);
  }

  static String describe(KillSwitchEntity killSwitch) {
    String target = killSwitch.getScope() == KillSwitchScope.GLOBAL
        ? "Global kill switch"
        : "Kill switch for " + killSwitch.getScope().name().toLowerCase(Locale.ROOT) + " " + killSwitch.getScopeValue();
    StringBuilder text = new StringBuilder(target).append(" is active");
    if (killSwitch.getReason() != null) {
      text.append(" (").append(killSwitch.getReason());
      if (killSwitch.getReasonDetail() != null && !killSwitch.getReasonDetail().isBlank()) {
        text.append(": ").append(killSwitch.getReasonDetail());
      }
      text.append(")");
    }
    if (killSwitch.getActivatedBy() != null) {
      text.append(", activated by ").append(killSwitch.getActivatedBy());
    }
    return text.toString();
  }
}
