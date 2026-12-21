package com.quant.finance.execution.service;

import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Decides an entry's protective orders from its strategy's modes. No IB and no database: the same inputs always give
 * the same orders, so every mode is unit-tested for long and short entries.
 *
 * <p>The fixed target and stop are measured from the signal bar, as before: a long's target is the bar high + TP%, its
 * stop the bar low - SL% (a short mirrors this). The levels the new modes add are measured from the expected entry
 * price (the limit price, else the signal's close): FIXED_THEN_TRAIL's activation and TRAIL_AFTER_TARGET's target. A
 * TRAIL order is sent without a start price, so IB starts trailing from the market when the entry fills.
 *
 * <p>Invariants: every entry gets exactly one stop child, placed last; a stop is always on the losing side of the
 * expected entry and a target on the winning side; an adjustment never moves the stop to a worse price than the fixed
 * stop it replaces. Anything else is refused with an {@link IllegalStateException} and the entry is not sent.
 */
public final class ProtectiveOrders {

  private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
  /** Widest trail accepted, in percent. */
  static final BigDecimal MAX_TRAIL = BigDecimal.valueOf(50);

  private ProtectiveOrders() {
  }

  public enum Role { TAKE_PROFIT, STOP }

  /**
   * IB adjustable stop: when the price reaches {@code triggerPrice}, IB turns the order into a TRAIL that starts at
   * {@code stopPrice} and trails by {@code trailingPercent}.
   */
  public record Adjustment(BigDecimal triggerPrice, BigDecimal stopPrice, BigDecimal trailingPercent) {
  }

  /**
   * One protective child as it is to be sent: a LMT ({@code limitPrice}), a STP ({@code stopPrice}) or a TRAIL
   * ({@code trailingPercent}), with an optional adjustment. {@code initialStop} is where the stop starts (for a TRAIL
   * an estimate from the expected entry, since IB starts it from the fill), shown to people only. Prices are on the
   * tick.
   */
  public record Child(Role role, OrderType type, BigDecimal limitPrice, BigDecimal stopPrice,
                      BigDecimal trailingPercent, Adjustment adjustment, BigDecimal initialStop) {
  }

  /** The settings that decide the protective orders; a strategy's, or a request's before it is saved. */
  public record Settings(StopMode stopMode, BigDecimal stopLossPercentage, BigDecimal trailingStopPercentage,
                         BigDecimal trailActivationPercentage, TakeProfitMode takeProfitMode,
                         BigDecimal takeProfitPercentage, BigDecimal lockInTrailingPercentage) {

    public StopMode stop() {
      return stopMode == null ? StopMode.FIXED : stopMode;
    }

    public TakeProfitMode takeProfit() {
      return takeProfitMode == null ? TakeProfitMode.FIXED : takeProfitMode;
    }

    /** The trail of TRAILING and FIXED_THEN_TRAIL: its own percent, else the stop-loss percent. */
    public BigDecimal trail() {
      return trailingStopPercentage != null ? trailingStopPercentage : stopLossPercentage;
    }
  }

  /** Why these settings can't protect an entry, as one sentence for EngineUI; empty when they can. */
  public static Optional<String> problem(Settings settings) {
    if (!positive(settings.stopLossPercentage()) || settings.stopLossPercentage().compareTo(HUNDRED) >= 0) {
      return Optional.of("Stop loss % must be above 0 and below 100");
    }
    if (!positive(settings.takeProfitPercentage())) {
      return Optional.of("Take profit % must be above 0");
    }
    StopMode stop = settings.stop();
    if (stop != StopMode.FIXED) {
      BigDecimal trail = settings.trail();
      if (!positive(trail) || trail.compareTo(MAX_TRAIL) > 0) {
        return Optional.of("Trailing stop % must be above 0 and at most " + MAX_TRAIL);
      }
    }
    if (stop == StopMode.FIXED_THEN_TRAIL && !positive(settings.trailActivationPercentage())) {
      return Optional.of("A stop that starts trailing later needs an activation % above 0");
    }
    if (settings.takeProfit() == TakeProfitMode.TRAIL_AFTER_TARGET) {
      if (stop != StopMode.FIXED) {
        return Optional.of("Trail after target works with a FIXED stop only: a trailing stop already locks in profit,"
            + " so pick take profit NONE or FIXED with it");
      }
      BigDecimal lockIn = settings.lockInTrailingPercentage();
      if (!positive(lockIn) || lockIn.compareTo(MAX_TRAIL) > 0) {
        return Optional.of("Lock-in trailing % must be above 0 and at most " + MAX_TRAIL);
      }
      if (lockIn.compareTo(settings.takeProfitPercentage()) >= 0) {
        return Optional.of("Lock-in trailing % must be below the take profit %, or reaching the target locks in"
            + " no profit");
      }
    }
    return Optional.empty();
  }

  /**
   * The protective children of an entry, take profit first (if any) and the stop last.
   *
   * @param entryAction   BUY opens a long, SELL a short
   * @param expectedEntry the entry's limit price, else the signal's close
   * @param fixedTarget   the FIXED target (bar high + TP% for a long)
   * @param fixedStop     the FIXED stop (bar low - SL% for a long)
   */
  public static List<Child> plan(Settings settings, Action entryAction, BigDecimal expectedEntry,
                                 BigDecimal fixedTarget, BigDecimal fixedStop) {
    problem(settings).ifPresent(reason -> {
      throw new IllegalStateException(reason);
    });
    if (entryAction != Action.BUY && entryAction != Action.SELL) {
      throw new IllegalStateException("Protective orders need a BUY or SELL entry, not " + entryAction);
    }
    if (!positive(expectedEntry) || !positive(fixedTarget) || !positive(fixedStop)) {
      throw new IllegalStateException("Protective orders need positive entry, target and stop prices (entry "
          + expectedEntry + ", target " + fixedTarget + ", stop " + fixedStop + ")");
    }
    boolean isLong = entryAction == Action.BUY;
    BigDecimal stop = tick(fixedStop);
    BigDecimal target = tick(fixedTarget);
    BigDecimal entry = tick(expectedEntry);
    if (isLong ? stop.compareTo(entry) >= 0 : stop.compareTo(entry) <= 0) {
      throw new IllegalStateException("The stop " + stop + " is not on the losing side of the expected entry "
          + entry + "; the entry is not sent");
    }

    List<Child> children = new ArrayList<>(2);
    TakeProfitMode takeProfit = settings.takeProfit();
    if (takeProfit == TakeProfitMode.FIXED) {
      if (isLong ? target.compareTo(entry) <= 0 : target.compareTo(entry) >= 0) {
        throw new IllegalStateException("The target " + target + " is not on the winning side of the expected"
            + " entry " + entry + "; the entry is not sent");
      }
      children.add(new Child(Role.TAKE_PROFIT, OrderType.LMT, target, null, null, null, null));
    }

    children.add(switch (settings.stop()) {
      case FIXED -> {
        Adjustment adjustment = takeProfit == TakeProfitMode.TRAIL_AFTER_TARGET
            ? adjustment(isLong, toProfit(isLong, entry, settings.takeProfitPercentage()),
                settings.lockInTrailingPercentage(), stop)
            : null;
        yield new Child(Role.STOP, OrderType.STP, null, stop, null, adjustment, stop);
      }
      case TRAILING -> new Child(Role.STOP, OrderType.TRAIL, null, null, settings.trail(), null,
          tick(toLoss(isLong, entry, settings.trail())));
      case FIXED_THEN_TRAIL -> new Child(Role.STOP, OrderType.STP, null, stop, null,
          adjustment(isLong, toProfit(isLong, entry, settings.trailActivationPercentage()), settings.trail(), stop),
          stop);
    });
    return List.copyOf(children);
  }

  /**
   * At {@code trigger} the stop becomes a trail of {@code trailPercent} starting {@code trailPercent} below the
   * trigger (above it for a short), but never at a worse price than {@code fixedStop}.
   */
  private static Adjustment adjustment(boolean isLong, BigDecimal trigger, BigDecimal trailPercent,
                                       BigDecimal fixedStop) {
    BigDecimal triggerPrice = tick(trigger);
    BigDecimal start = tick(toLoss(isLong, triggerPrice, trailPercent));
    BigDecimal notWorse = isLong ? start.max(fixedStop) : start.min(fixedStop);
    return new Adjustment(triggerPrice, notWorse, trailPercent);
  }

  /** {@code price} moved {@code percent} in the trade's favour. */
  static BigDecimal toProfit(boolean isLong, BigDecimal price, BigDecimal percent) {
    BigDecimal move = price.multiply(percent).divide(HUNDRED);
    return isLong ? price.add(move) : price.subtract(move);
  }

  /** {@code price} moved {@code percent} against the trade. */
  static BigDecimal toLoss(boolean isLong, BigDecimal price, BigDecimal percent) {
    BigDecimal move = price.multiply(percent).divide(HUNDRED);
    return isLong ? price.subtract(move) : price.add(move);
  }

  /** On the tick: 0.01 from 1 up, 0.0001 below (the rule EngineUtil.snapToTick uses), rounded half up. */
  static BigDecimal tick(BigDecimal price) {
    int scale = price.compareTo(BigDecimal.ONE) >= 0 ? 2 : 4;
    return price.setScale(scale, RoundingMode.HALF_UP);
  }

  private static boolean positive(BigDecimal value) {
    return value != null && value.signum() > 0;
  }
}
