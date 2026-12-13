package com.quant.finance.execution.service;

import com.quant.finance.execution.dto.api.KillSwitchDto;
import com.quant.finance.execution.dto.api.KillSwitchRequest;
import com.quant.finance.execution.entity.KillSwitchEntity;
import com.quant.finance.execution.enums.KillSwitchAction;
import com.quant.finance.execution.enums.KillSwitchReason;
import com.quant.finance.execution.enums.KillSwitchScope;
import com.quant.finance.execution.repository.KillSwitchRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Creates, changes, activates and deactivates kill switches. Activating blocks new orders in the switch's scope
 * (enforced by {@link KillSwitchGuard}) and, depending on its trigger action, also cancels open orders and closes
 * positions in that scope.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KillSwitchService {

  /** What activating did, for the caller to show. */
  public record ActivationResult(KillSwitchDto killSwitch, List<String> actions) {
  }

  private final KillSwitchRepository repository;
  private final KillSwitchGuard guard;
  private final OrderService orderService;
  private final PositionCloseService positionCloseService;
  private final NotificationService notificationService;

  @Transactional(readOnly = true)
  public List<KillSwitchDto> list() {
    return repository.findAllByOrderByIdAsc().stream().map(this::toDto).toList();
  }

  @Transactional
  public KillSwitchDto create(KillSwitchRequest request, String user) {
    String scopeValue = normalizedScopeValue(request);
    ensureUnique(request.scope(), scopeValue, null);
    KillSwitchEntity killSwitch = KillSwitchEntity.builder().scope(request.scope()).scopeValue(scopeValue).build();
    apply(killSwitch, request);
    KillSwitchEntity saved = repository.save(killSwitch);
    log.info("Kill switch {} {} (id={}) created by {}", saved.getScope(), saved.getScopeValue(), saved.getId(), user);
    return toDto(saved);
  }

  @Transactional
  public KillSwitchDto update(int id, KillSwitchRequest request, String user) {
    KillSwitchEntity killSwitch = find(id);
    String scopeValue = normalizedScopeValue(request);
    ensureUnique(request.scope(), scopeValue, id);
    killSwitch.setScope(request.scope());
    killSwitch.setScopeValue(scopeValue);
    apply(killSwitch, request);
    log.info("Kill switch id={} updated by {}", id, user);
    return toDto(repository.save(killSwitch));
  }

  @Transactional
  public void delete(int id, String user) {
    KillSwitchEntity killSwitch = find(id);
    if (killSwitch.isActive()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Deactivate kill switch " + id + " before deleting it");
    }
    repository.delete(killSwitch);
    log.info("Kill switch id={} ({} {}) deleted by {}", id, killSwitch.getScope(), killSwitch.getScopeValue(), user);
  }

  /** Activates the switch and runs its trigger action. Activating an active switch only re-runs the action. */
  @Transactional
  public ActivationResult activate(int id, KillSwitchReason reason, String detail, String user) {
    KillSwitchEntity killSwitch = find(id);
    killSwitch.setActive(true);
    killSwitch.setReason(reason);
    killSwitch.setReasonDetail(StringUtils.abbreviate(detail, 500));
    killSwitch.setActivatedAt(LocalDateTime.now());
    killSwitch.setActivatedBy(user);
    KillSwitchEntity saved = repository.save(killSwitch);

    String text = KillSwitchGuard.describe(saved);
    log.warn("KILL SWITCH ON: {}", text);
    notificationService.notify("🛑 " + text);

    List<String> actions = runTriggerAction(saved, user);
    return new ActivationResult(toDto(saved), actions);
  }

  @Transactional
  public KillSwitchDto deactivate(int id, String user) {
    KillSwitchEntity killSwitch = find(id);
    killSwitch.setActive(false);
    killSwitch.setDeactivatedAt(LocalDateTime.now());
    killSwitch.setDeactivatedBy(user);
    KillSwitchEntity saved = repository.save(killSwitch);
    String target = saved.getScope() == KillSwitchScope.GLOBAL ? "global" : saved.getScope() + " " + saved.getScopeValue();
    log.warn("KILL SWITCH OFF: {} by {}", target, user);
    notificationService.notify("✅ Kill switch " + target + " deactivated by " + user);
    return toDto(saved);
  }

  /** Finds or creates the GLOBAL switch and activates it: the big red button. */
  @Transactional
  public ActivationResult stopAllTrading(String detail, KillSwitchAction action, String user) {
    KillSwitchEntity global = repository.findAllByOrderByIdAsc().stream()
        .filter(k -> k.getScope() == KillSwitchScope.GLOBAL)
        .findFirst()
        .orElseGet(() -> repository.save(KillSwitchEntity.builder().scope(KillSwitchScope.GLOBAL).build()));
    if (action != null) {
      global.setTriggerAction(action);
      repository.save(global);
    }
    return activate(global.getId(), KillSwitchReason.MANUAL, detail, user);
  }

  private List<String> runTriggerAction(KillSwitchEntity killSwitch, String user) {
    List<String> actions = new ArrayList<>();
    actions.add("New orders blocked");
    KillSwitchAction action = killSwitch.getTriggerAction();
    if (action == KillSwitchAction.CANCEL_OPEN_ORDERS || action == KillSwitchAction.ALL) {
      actions.add(cancelOpenOrders(killSwitch));
    }
    if (action == KillSwitchAction.CLOSE_POSITIONS || action == KillSwitchAction.ALL) {
      actions.addAll(closePositions(killSwitch, user));
    }
    actions.forEach(a -> log.warn("Kill switch id={} action: {}", killSwitch.getId(), a));
    return actions;
  }

  private String cancelOpenOrders(KillSwitchEntity killSwitch) {
    try {
      return switch (killSwitch.getScope()) {
        case GLOBAL -> {
          orderService.cancelOpenOrders();
          yield "Cancel sent for all open orders";
        }
        case SYMBOL -> {
          orderService.cancelOrderBy(killSwitch.getScopeValue());
          yield "Cancel sent for open orders in " + killSwitch.getScopeValue();
        }
        case STRATEGY -> "Cancel sent for " + orderService.cancelOpenOrdersOfStrategy(killSwitch.getScopeValue())
            + " open order(s) of strategy " + killSwitch.getScopeValue();
      };
    } catch (Exception e) {
      log.error("Kill switch id={} could not cancel orders", killSwitch.getId(), e);
      return "Cancelling open orders failed: " + e.getMessage();
    }
  }

  private List<String> closePositions(KillSwitchEntity killSwitch, String user) {
    try {
      return switch (killSwitch.getScope()) {
        case GLOBAL -> positionCloseService.closeAll(user);
        case SYMBOL -> List.of(positionCloseService.close(killSwitch.getScopeValue(), user));
        case STRATEGY -> List.of("Positions are not tracked per strategy; close them by symbol if needed");
      };
    } catch (PositionCloseService.CloseRefusedException e) {
      return List.of("Close skipped: " + e.getMessage());
    } catch (Exception e) {
      log.error("Kill switch id={} could not close positions", killSwitch.getId(), e);
      return List.of("Closing positions failed: " + e.getMessage());
    }
  }

  private KillSwitchEntity find(int id) {
    return repository.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Kill switch " + id + " not found"));
  }

  private KillSwitchDto toDto(KillSwitchEntity killSwitch) {
    return KillSwitchDto.of(killSwitch, guard.isBlockingNow(killSwitch));
  }

  private static String normalizedScopeValue(KillSwitchRequest request) {
    if (request.scope() == KillSwitchScope.GLOBAL) {
      return null;
    }
    if (StringUtils.isBlank(request.scopeValue())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "scopeValue (the " + request.scope().name().toLowerCase(Locale.ROOT) + ") is required for a " + request.scope()
              + " kill switch");
    }
    String value = request.scopeValue().trim();
    return request.scope() == KillSwitchScope.SYMBOL ? value.toUpperCase(Locale.ROOT) : value;
  }

  private void ensureUnique(KillSwitchScope scope, String scopeValue, Integer ownId) {
    boolean taken = repository.findAll().stream()
        .anyMatch(k -> !Objects.equals(k.getId(), ownId) && k.getScope() == scope
            && Strings.CI.equals(k.getScopeValue(), scopeValue));
    if (taken) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A kill switch for " + scope
          + (scopeValue != null ? " " + scopeValue : "") + " already exists");
    }
  }

  private static void apply(KillSwitchEntity killSwitch, KillSwitchRequest request) {
    if ((request.scheduledStart() == null) != (request.scheduledEnd() == null)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Set both scheduledStart and scheduledEnd, or neither");
    }
    killSwitch.setTriggerAction(request.triggerAction() != null
        ? request.triggerAction() : KillSwitchAction.BLOCK_NEW_ORDERS);
    killSwitch.setMaxDailyLoss(request.maxDailyLoss());
    killSwitch.setMaxOrderCount(request.maxOrderCount());
    killSwitch.setMaxErrorCount(request.maxErrorCount());
    killSwitch.setOrderWindowMinutes(request.orderWindowMinutes());
    killSwitch.setScheduledStart(request.scheduledStart());
    killSwitch.setScheduledEnd(request.scheduledEnd());
  }
}
