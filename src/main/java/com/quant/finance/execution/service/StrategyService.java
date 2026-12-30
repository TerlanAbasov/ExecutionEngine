package com.quant.finance.execution.service;

import com.ib.client.Types.Action;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.entity.AlertEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.AlertState;
import com.quant.finance.execution.enums.PositionType;
import com.quant.finance.execution.enums.StrategyStatus;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.StrategyRepository;
import com.quant.finance.execution.util.EngineUtil;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import java.math.BigDecimal;
import com.ib.client.OrderType;
import com.quant.finance.execution.marketdata.MarketHoursService;
import com.quant.finance.execution.marketdata.TradingHours;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class StrategyService {
  /** IB answers contract requests on its own reader thread; this carries the caller's trace over to it. */
  private static final ContextSnapshotFactory CONTEXT_SNAPSHOTS = ContextSnapshotFactory.builder().build();
  private static final java.time.Duration MARKET_HOURS_WAIT = java.time.Duration.ofSeconds(10);
  private static final java.time.format.DateTimeFormatter OPENS =
      java.time.format.DateTimeFormatter.ofPattern("EEE d MMM HH:mm z", java.util.Locale.ENGLISH);

  private final StrategyRepository repository;
  private final NotificationService notificationService;
  private final PositionService positionService;
  private final AlertService alertService;
  private final ContractService contractService;
  private final TradeService tradeService;
  private final KillSwitchGuard killSwitchGuard;
  private final MarketHoursService marketHours;
  private final OrderService orderService;
  private final EndOfDayCloseService endOfDayClose;

  public void executeStrategy(AlertEntity alert) {
    try {
      StrategyCheck check = checkStrategy(alert.getStrategy(), alert.getHigh());
      if (check.isRefused()) {
        alertService.updateStateAndDescription(alert, AlertState.FAILED, check.refusal());
        return;
      }
      Optional<StrategyEntity> optionalStrategy = Optional.of(check.strategy());

      String symbol = alert.getSymbol();
      if (alert.getAssetClass().equals("CRYPTO")) {
        symbol = EngineUtil.extractCryptoBaseSymbol(alert.getSymbol());
      }

      Position position = positionService.getPositionBySymbol(symbol);

      log.info("Position validation. alertSymbol={}, existingPosition={}", symbol, position);

      if (!checkIfQuantityExecutable(alert, optionalStrategy.get(), position)) {
        alertService.updateStateAndDescription(alert, AlertState.PROCESSED,
            "Quantity check is false.");
        return;
      }

      Optional<String> blocked = tradingRefusal(optionalStrategy.get(), symbol, alert.getAction(), position);
      if (blocked.isEmpty() && !"CRYPTO".equals(alert.getAssetClass())) {
        blocked = marketClosedRefusal(optionalStrategy.get(), symbol, alert.getAction(), position, false);
      }
      if (blocked.isEmpty() && !"CRYPTO".equals(alert.getAssetClass())) {
        blocked = endOfDayClose.entryRefusal(symbol, closes(alert.getAction(), position));
      }
      if (blocked.isPresent()) {
        alertService.updateStateAndDescription(alert, AlertState.PROCESSED, "Refused: " + blocked.get());
        notificationService.notify("Alert refused: " + blocked.get());
        return;
      }
      if (!"CRYPTO".equals(alert.getAssetClass())) {
        orderService.cancelUnfilledEntries(symbol, optionalStrategy.get());
      }

      ContextSnapshot trace = CONTEXT_SNAPSHOTS.captureAll();
      contractService.requestContract(alert.getSymbol(), alert.getAssetClass())
          .orTimeout(30, TimeUnit.SECONDS)
          .thenAccept(trace.wrap(contractDetails -> {

            tradeService.trade(alert, optionalStrategy.get(), contractDetails,
                position);

          }))
          .exceptionally(ex -> {
            try (ContextSnapshot.Scope scope = trace.setThreadLocals()) {
              log.error("Contract request failed for {}", alert.getSymbol(), ex);
              notificationService.notify("Contract request failed: " + ex.getMessage());
            }
            return null;
          });
    } catch (Exception e) {
      log.error("Failed to request positions", e);
      notificationService.notify("Failed to request positions: " + e.getMessage());
      return;
    }
  }

  /**
   * Why a command did not go out. {@code ignored}: nothing was wrong, the account already holds the position the
   * signal asks for (a SELL while short, a BUY while long), so there was nothing to do; otherwise a rule refused it.
   */
  public record Refusal(String reason, boolean ignored) {
    static Optional<Refusal> of(String reason) {
      return Optional.of(new Refusal(reason, false));
    }
  }

  /**
   * A signal for the direction already held: a strategy turning SHORT again (after a flat bar) while the account is
   * still short. Opening more would double the position and closing takes the opposite side, so it is ignored.
   */
  static Optional<String> alreadyHeld(Action action, String symbol, Position position, StrategyEntity strategy) {
    double held = position != null && position.getQuantity() != null ? position.getQuantity() : 0d;
    if ((Action.SELL.equals(action) && held < 0) || (Action.BUY.equals(action) && held > 0)) {
      String side = held < 0 ? "short" : "long";
      return Optional.of("Already " + side + " " + new java.text.DecimalFormat("0.####").format(Math.abs(held)) + " "
          + symbol + ": " + action + " from " + strategy.getName() + " ignored (it would add to the position)");
    }
    return Optional.empty();
  }

  /**
   * Checks the command and requests its contract; the order itself is placed once IB answers.
   *
   * @return why the command was refused, or empty when it was accepted
   */
  public Optional<Refusal> executeStrategy(TradeCommandDto tradeCommandDto) {
    try {
      StrategyCheck check = checkStrategy(tradeCommandDto.getStrategy(), tradeCommandDto.getHigh());
      if (check.isRefused()) {
        return Refusal.of(check.refusal());
      }
      Optional<StrategyEntity> optionalStrategy = Optional.of(check.strategy());

      String symbol = tradeCommandDto.getIdentifier();
      Position position = positionService.getPositionBySymbol(symbol);

      log.info("Position validation. alertSymbol={}, existingPosition={}", symbol, position);

      Optional<String> alreadyHeld = alreadyHeld(tradeCommandDto.getAction(), symbol, position,
          optionalStrategy.get());
      if (alreadyHeld.isPresent()) {
        log.info("Command ignored: {}", alreadyHeld.get());
        return Optional.of(new Refusal(alreadyHeld.get(), true));
      }
      if (!checkIfQuantityExecutable(tradeCommandDto, optionalStrategy.get(), position)) {
        log.error("Quantity check is false for {}", tradeCommandDto);
        return Refusal.of("Quantity check failed: " + tradeCommandDto.getAction() + " " + symbol
            + " is not allowed with the current position");
      }

      Optional<String> blocked =
          tradingRefusal(optionalStrategy.get(), symbol, tradeCommandDto.getAction(), position);
      if (blocked.isEmpty()) {
        blocked = marketClosedRefusal(optionalStrategy.get(), symbol, tradeCommandDto.getAction(), position,
            Boolean.TRUE.equals(tradeCommandDto.getOutsideRth()));
      }
      if (blocked.isEmpty()) {
        blocked = endOfDayClose.entryRefusal(symbol, closes(tradeCommandDto.getAction(), position));
      }
      if (blocked.isPresent()) {
        log.warn("Command refused: {}", blocked.get());
        return blocked.map(reason -> new Refusal(reason, false));
      }
      orderService.cancelUnfilledEntries(symbol, optionalStrategy.get());

      ContextSnapshot trace = CONTEXT_SNAPSHOTS.captureAll();
      contractService.requestContract(tradeCommandDto.getIdentifier(), "STK")
          .orTimeout(30, TimeUnit.SECONDS)
          .thenAccept(trace.wrap(contractDetails -> {

            tradeService.trade(tradeCommandDto, optionalStrategy.get(), contractDetails,
                position);

          }))
          .exceptionally(ex -> {
            try (ContextSnapshot.Scope scope = trace.setThreadLocals()) {
              log.error("Contract request failed for {}", tradeCommandDto.getIdentifier(), ex);
              notificationService.notify("Contract request failed: " + ex.getMessage());
            }
            return null;
          });
      return Optional.empty();
    } catch (Exception e) {
      log.error("Failed to request positions", e);
      notificationService.notify("Failed to request positions: " + e.getMessage());
      return Refusal.of("Failed to request positions: " + e.getMessage());
    }
  }

  private boolean checkIfQuantityExecutable(AlertEntity alert, StrategyEntity strategy,
                                            Position position) {
    Action action = alert.getAction();
    double existingQuantity = position != null ? position.getQuantity() : 0d;

    boolean executable =
        isActionAllowed(strategy.getPositionType(), action, existingQuantity);

    if (executable && alert.getAssetClass().equals("CRYPTO")
        && Action.SELL.equals(action) && existingQuantity == 0) {
      log.info("Short selling is not supported for crypto. symbol={}", alert.getSymbol());
      executable = false;
    }

    if (!executable) {
      String message = String.format(
          "Quantity check is false. symbol=%s, peerSymbol=%s, action=%s, "
              + "positionType=%s, existingQuantity=%.2f",
          alert.getSymbol(), alert.getPeerSymbol(), action, strategy.getPositionType(),
          existingQuantity);
      log.info(message);
      notificationService.notify(message);
    }

    return executable;
  }

  private boolean checkIfQuantityExecutable(TradeCommandDto tradeCommandDto,
                                            StrategyEntity strategy, Position position) {
    Action action = tradeCommandDto.getAction();
    double existingQuantity = position != null ? position.getQuantity() : 0d;

    boolean executable =
        isActionAllowed(strategy.getPositionType(), action, existingQuantity);

    if (!executable) {
      String message = String.format(
          "Quantity check is false. symbol=%s, action=%s, positionType=%s, existingQuantity=%.2f",
          tradeCommandDto.getIdentifier(), action, strategy.getPositionType(), existingQuantity);
      log.info(message);
      notificationService.notify(message);
    }

    return executable;
  }

  /**
   * Opens only from a flat position; closes only the side the strategy trades.
   */
  private boolean isActionAllowed(PositionType positionType, Action action,
                                  double existingQuantity) {
    return switch (positionType) {
      case LONG, LONG_DAY -> (Action.BUY.equals(action) && existingQuantity == 0)
          || (Action.SELL.equals(action) && existingQuantity > 0);
      case SHORT -> (Action.SELL.equals(action) && existingQuantity == 0)
          || (Action.BUY.equals(action) && existingQuantity < 0);
      case LONG_SHORT -> (Action.BUY.equals(action) && existingQuantity <= 0)
          || (Action.SELL.equals(action) && existingQuantity >= 0);
    };
  }

  /** The strategy a trade should use, or why it can't be used. */
  public record StrategyCheck(StrategyEntity strategy, String refusal) {
    public boolean isRefused() {
      return refusal != null;
    }
  }

  public StrategyCheck checkStrategy(String strategyName, BigDecimal barHighValue) {
    Optional<StrategyEntity> optionalStrategy = repository.findByName(strategyName);

    if (optionalStrategy.isEmpty() || optionalStrategy.get().getStatus() == StrategyStatus.DELETED) {
      String message = String.format("Strategy '%s' not found", strategyName);
      log.error(message);
      notificationService.notify(message);
      return new StrategyCheck(null, message);
    }

    StrategyEntity strategyEntity = optionalStrategy.get();
    if (barHighValue == null) {
      String message = String.format("Strategy '%s': the bar high price is required to size the order",
          strategyName);
      log.error(message);
      return new StrategyCheck(null, message);
    }
    if (strategyEntity.getMaxPositionAmount().compareTo(barHighValue) < 0) {
      String message = String.format("Strategy '%s': max position amount %s is below the price %s",
          strategyName, strategyEntity.getMaxPositionAmount(), barHighValue);
      log.error(message);
      return new StrategyCheck(null, message);
    }

    return new StrategyCheck(strategyEntity, null);
  }

  /**
   * An entry (an order that doesn't close the position) while the regular session is closed: IB would hold a DAY
   * order until the open, so signals sent overnight piled up and all went out at 09:30. Allowed in pre-market and
   * after-hours only when the command asks for it ({@code outsideRth}) and the strategy's order for that side is a
   * limit order (IB never fills market orders outside regular hours). Exits are never refused. Without the hours
   * (IB doesn't answer), the entry is let through: the order needs IB anyway.
   */
  Optional<String> marketClosedRefusal(StrategyEntity strategy, String symbol, Action action, Position position,
                                       boolean outsideRth) {
    if (closes(action, position)) {
      return Optional.empty();
    }
    Optional<TradingHours> known = marketHours.hoursIfKnown(symbol, MARKET_HOURS_WAIT);
    if (known.isEmpty()) {
      return Optional.empty();
    }
    TradingHours hours = known.get();
    Instant now = marketHours.now();
    if (hours.regularOpen(now)) {
      return Optional.empty();
    }
    String what = action + " " + symbol + " (" + strategy.getName() + ")";
    if (outsideRth && hours.extendedOpen(now)) {
      OrderType type = action == Action.BUY ? strategy.getBuyOrderType() : strategy.getSellOrderType();
      if (type == OrderType.LMT) {
        log.info("{} goes out in extended hours as a limit order", what);
        return Optional.empty();
      }
      return Optional.of(what + " not sent: outside regular hours only limit orders fill, and strategy '"
          + strategy.getName() + "' uses " + type + " for " + action);
    }
    String opens = hours.currentOrNextRegular(now)
        .map(s -> "; the regular session opens " + OPENS.withZone(hours.zone()).format(s.start()))
        .orElse("");
    return Optional.of(what + " not sent: the market is closed" + opens);
  }

  private static boolean closes(Action action, Position position) {
    double existingQuantity = position != null && position.getQuantity() != null ? position.getQuantity() : 0d;
    return (Action.SELL.equals(action) && existingQuantity > 0) || (Action.BUY.equals(action) && existingQuantity < 0);
  }

  /**
   * Why a trade that passed the position rules may still not go out: the strategy is stopped (it may only close
   * positions) or a kill switch covers the strategy or the symbol.
   */
  private Optional<String> tradingRefusal(StrategyEntity strategy, String symbol, Action action,
                                          Position position) {
    double existingQuantity = position != null ? position.getQuantity() : 0d;
    boolean closes = (Action.SELL.equals(action) && existingQuantity > 0)
        || (Action.BUY.equals(action) && existingQuantity < 0);
    if (strategy.getStatus() == StrategyStatus.STOPPED && !closes) {
      return Optional.of("Strategy '" + strategy.getName() + "' is stopped; it may only close positions");
    }
    return killSwitchGuard.blockingReason(strategy.getName(), symbol);
  }
}
