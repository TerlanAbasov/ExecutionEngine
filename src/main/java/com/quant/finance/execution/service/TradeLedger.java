package com.quant.finance.execution.service;

import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.model.ClosedTrade;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Splits a symbol's fills into closed trades. It walks back from the position IB reports now, so each fill's position
 * before and after is known without the full history: a trade runs from a fill that opens from flat to the fill that
 * brings the position back to 0. A fill that turns a long into a short (or back) in one go makes its trade unknown,
 * and it is left out; so is a trade that was already open before the first fill given.
 */
public final class TradeLedger {

  /** The user DecisionEngine calls ExecutionEngine as: its orders are strategy signals. */
  static final String DECISION_ENGINE = "decision-engine";
  private static final double EPSILON = 1e-9;

  private TradeLedger() {
  }

  /** The closed trades in {@code fills} (oldest first), oldest first; {@code positionNow} is IB's position now. */
  public static List<ClosedTrade> closedTrades(List<ExecutionEntity> fills, double positionNow) {
    List<ExecutionEntity> list = unique(fills);
    int n = list.size();
    double[] before = new double[n];
    double[] after = new double[n];
    double position = positionNow;
    for (int i = n - 1; i >= 0; i--) {
      after[i] = position;
      before[i] = position - signed(list.get(i));
      position = before[i];
    }
    List<ClosedTrade> trades = new ArrayList<>();
    int start = -1;
    boolean valid = false;
    for (int i = 0; i < n; i++) {
      if (start < 0) {
        if (flat(before[i]) && !flat(after[i])) {
          start = i;
          valid = true;
        }
      } else if (Math.signum(before[i]) * Math.signum(after[i]) < 0) {
        valid = false;
      }
      if (start >= 0 && flat(after[i])) {
        if (valid) {
          trades.add(trade(list.subList(start, i + 1)));
        }
        start = -1;
      }
    }
    return trades;
  }

  private static ClosedTrade trade(List<ExecutionEntity> fills) {
    ExecutionEntity first = fills.get(0);
    ExecutionEntity last = fills.get(fills.size() - 1);
    boolean longSide = signed(first) > 0;
    double opened = 0;
    BigDecimal openValue = BigDecimal.ZERO;
    double closed = 0;
    BigDecimal closeValue = BigDecimal.ZERO;
    BigDecimal gross = BigDecimal.ZERO;
    BigDecimal commission = BigDecimal.ZERO;
    boolean commissionComplete = true;
    for (ExecutionEntity fill : fills) {
      double quantity = fill.getFilledQuantity();
      BigDecimal value = fill.getPrice().multiply(BigDecimal.valueOf(quantity));
      boolean buy = signed(fill) > 0;
      gross = buy ? gross.subtract(value) : gross.add(value);
      if (buy == longSide) {
        opened += quantity;
        openValue = openValue.add(value);
      } else {
        closed += quantity;
        closeValue = closeValue.add(value);
      }
      if (fill.getCommission() == null) {
        commissionComplete = false;
      } else {
        commission = commission.add(fill.getCommission());
      }
    }
    BigDecimal entryPrice = openValue.divide(BigDecimal.valueOf(opened), 6, RoundingMode.HALF_UP);
    BigDecimal exitPrice = closeValue.divide(BigDecimal.valueOf(closed), 6, RoundingMode.HALF_UP);
    BigDecimal net = gross.subtract(commission);
    BigDecimal percent = openValue.signum() == 0 ? BigDecimal.ZERO
        : net.multiply(BigDecimal.valueOf(100)).divide(openValue, 4, RoundingMode.HALF_UP);
    return new ClosedTrade(first.getOrder().getSymbol(), longSide, opened, entryPrice, exitPrice,
        gross.setScale(2, RoundingMode.HALF_UP), commission.setScale(2, RoundingMode.HALF_UP),
        net.setScale(2, RoundingMode.HALF_UP), percent, first.getCreatedAt(), last.getCreatedAt(),
        OrderService.strategyName(first.getOrder()).orElse(null), reason(last.getOrder()), commissionComplete,
        last.getExecId(), last.getOrder().getBrokerOrderId());
  }

  /** What the closing order was, in words. */
  static String reason(OrderEntity order) {
    String by = order.getCreatedBy();
    OrderType type = order.getOrderType();
    boolean stopType = type == OrderType.STP || type == OrderType.STP_LMT || type == OrderType.TRAIL
        || type == OrderType.TRAIL_LIMIT;
    if (order.getParentOrderId() != null && type == OrderType.LMT) {
      return "take-profit";
    }
    if (order.getParentOrderId() != null || stopType) {
      if (type == OrderType.TRAIL || type == OrderType.TRAIL_LIMIT || order.getTriggerPrice() != null
          || StopTrailer.PLACER.equals(by)) {
        return "trailing stop";
      }
      return ProtectionGuard.PLACER.equals(by) ? "stop (set by the protection guard)" : "stop";
    }
    if (EndOfDayCloseService.ACTOR.equals(by)) {
      return "end-of-day close";
    }
    if (ProtectionGuard.PLACER.equals(by)) {
      return "closed by the protection guard";
    }
    if (OrderService.ALERT_PLACER.equals(by)) {
      return "TradingView alert";
    }
    if (by == null || DECISION_ENGINE.equals(by)) {
      return "strategy exit";
    }
    return "closed by " + by;
  }

  private static double signed(ExecutionEntity fill) {
    double quantity = fill.getFilledQuantity() == null ? 0 : fill.getFilledQuantity();
    return fill.getOrder().getAction() == Types.Action.BUY ? quantity : -quantity;
  }

  private static boolean flat(double position) {
    return Math.abs(position) < EPSILON;
  }

  /** IB can send a fill again (after a reconnect); each execId counts once. */
  private static List<ExecutionEntity> unique(List<ExecutionEntity> fills) {
    Set<String> seen = new HashSet<>();
    return fills.stream()
        .filter(f -> f.getOrder() != null && f.getPrice() != null && f.getFilledQuantity() != null)
        .filter(f -> f.getExecId() == null || seen.add(f.getExecId()))
        .toList();
  }
}
