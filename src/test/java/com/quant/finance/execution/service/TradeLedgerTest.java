package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.model.ClosedTrade;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class TradeLedgerTest {

  private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 30, 18, 0);
  private int execs;

  static OrderEntity order(int id, Types.Action action, OrderType type, String by) {
    return OrderEntity.builder().brokerOrderId(id).symbol("TQQQ").action(action).orderType(type).createdBy(by)
        .strategy(StrategyEntity.builder().name("kalman_trend").build()).build();
  }

  ExecutionEntity fill(OrderEntity order, double quantity, String price, String commission, int minutes) {
    return ExecutionEntity.builder().execId("e" + (++execs)).order(order).filledQuantity(quantity)
        .price(new BigDecimal(price)).commission(commission == null ? null : new BigDecimal(commission))
        .createdAt(T0.plusMinutes(minutes)).build();
  }

  @Test
  void aShortRoundTripHasItsPricesPnlAndPercent() {
    OrderEntity entry = order(1, Types.Action.SELL, OrderType.MKT, "decision-engine");
    OrderEntity exit = order(2, Types.Action.BUY, OrderType.MKT, "decision-engine");

    List<ClosedTrade> trades = TradeLedger.closedTrades(List.of(
        fill(entry, 195, "52.06", "1.05", 0), fill(exit, 195, "49.91", "1.05", 1872)), 0);

    assertThat(trades).hasSize(1);
    ClosedTrade trade = trades.get(0);
    assertThat(trade.longSide()).isFalse();
    assertThat(trade.quantity()).isEqualTo(195);
    assertThat(trade.entryPrice()).isEqualByComparingTo("52.06");
    assertThat(trade.exitPrice()).isEqualByComparingTo("49.91");
    assertThat(trade.gross()).isEqualByComparingTo("419.25");
    assertThat(trade.commission()).isEqualByComparingTo("2.10");
    assertThat(trade.net()).isEqualByComparingTo("417.15");
    assertThat(trade.percent()).isEqualByComparingTo("4.1092");
    assertThat(trade.reason()).isEqualTo("strategy exit");
    assertThat(trade.strategy()).isEqualTo("kalman_trend");
    assertThat(trade.closingOrderId()).isEqualTo(2);
    assertThat(trade.commissionComplete()).isTrue();
  }

  @Test
  void scalingInAndOutAveragesThePrices() {
    OrderEntity buy1 = order(1, Types.Action.BUY, OrderType.MKT, "decision-engine");
    OrderEntity buy2 = order(2, Types.Action.BUY, OrderType.MKT, "decision-engine");
    OrderEntity takeProfit = OrderEntity.builder().brokerOrderId(3).parentOrderId(1).symbol("TQQQ")
        .action(Types.Action.SELL).orderType(OrderType.LMT).build();

    List<ClosedTrade> trades = TradeLedger.closedTrades(List.of(
        fill(buy1, 100, "10", "1", 0), fill(buy2, 100, "12", "1", 5),
        fill(takeProfit, 50, "13", "0.5", 9), fill(takeProfit, 150, "13", null, 9)), 0);

    ClosedTrade trade = trades.get(0);
    assertThat(trade.longSide()).isTrue();
    assertThat(trade.quantity()).isEqualTo(200);
    assertThat(trade.entryPrice()).isEqualByComparingTo("11");
    assertThat(trade.exitPrice()).isEqualByComparingTo("13");
    assertThat(trade.net()).isEqualByComparingTo("397.50");
    assertThat(trade.reason()).isEqualTo("take-profit");
    assertThat(trade.commissionComplete()).isFalse();
  }

  @Test
  void onlyTradesThatOpenedAndClosedInsideTheFillsCount() {
    OrderEntity sell = order(1, Types.Action.SELL, OrderType.MKT, "decision-engine");
    OrderEntity buy = order(2, Types.Action.BUY, OrderType.MKT, "decision-engine");
    OrderEntity buyAgain = order(3, Types.Action.BUY, OrderType.MKT, "decision-engine");

    // 100 were already short before the first fill; the second trade is still open (IB holds 50 now)
    List<ClosedTrade> trades = TradeLedger.closedTrades(List.of(
        fill(buy, 100, "20", "1", 0),
        fill(buyAgain, 80, "21", "1", 10), fill(sell, 80, "22", "1", 20),
        fill(buyAgain, 50, "23", "1", 30)), 50);

    assertThat(trades).extracting(ClosedTrade::lastExecId).containsExactly("e3");
  }

  @Test
  void aFillThatTurnsLongIntoShortLeavesItsTradeOutAndARepeatedFillCountsOnce() {
    OrderEntity buy = order(1, Types.Action.BUY, OrderType.MKT, "decision-engine");
    OrderEntity reverse = order(2, Types.Action.SELL, OrderType.MKT, "admin");
    OrderEntity cover = order(3, Types.Action.BUY, OrderType.MKT, "admin");
    ExecutionEntity first = fill(buy, 10, "5", "1", 0);
    ExecutionEntity again = ExecutionEntity.builder().execId(first.getExecId()).order(buy).filledQuantity(10d)
        .price(new BigDecimal("5")).createdAt(T0).build();

    assertThat(TradeLedger.closedTrades(List.of(first, again, fill(reverse, 20, "6", "1", 1),
        fill(cover, 10, "5.5", "1", 2)), 0)).isEmpty();
    assertThat(TradeLedger.closedTrades(List.of(first, again, fill(reverse, 10, "6", "1", 1)), 0))
        .singleElement().extracting(ClosedTrade::reason).isEqualTo("closed by admin");
  }

  @Test
  void theReasonSaysWhatClosedIt() {
    assertThat(TradeLedger.reason(OrderEntity.builder().parentOrderId(1).orderType(OrderType.STP).build()))
        .isEqualTo("stop");
    assertThat(TradeLedger.reason(OrderEntity.builder().parentOrderId(1).orderType(OrderType.TRAIL).build()))
        .isEqualTo("trailing stop");
    assertThat(TradeLedger.reason(OrderEntity.builder().orderType(OrderType.STP).createdBy("stop-trailer").build()))
        .isEqualTo("trailing stop");
    assertThat(TradeLedger.reason(OrderEntity.builder().orderType(OrderType.STP).createdBy("protection-guard")
        .build())).isEqualTo("stop (set by the protection guard)");
    assertThat(TradeLedger.reason(OrderEntity.builder().orderType(OrderType.MKT).createdBy("protection-guard")
        .build())).isEqualTo("closed by the protection guard");
    assertThat(TradeLedger.reason(OrderEntity.builder().orderType(OrderType.MKT).createdBy("end-of-day close")
        .build())).isEqualTo("end-of-day close");
    assertThat(TradeLedger.reason(OrderEntity.builder().orderType(OrderType.MKT).createdBy("tradingview").build()))
        .isEqualTo("TradingView alert");
  }
}
