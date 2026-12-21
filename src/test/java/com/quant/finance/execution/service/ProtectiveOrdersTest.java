package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import com.quant.finance.execution.service.ProtectiveOrders.Child;
import com.quant.finance.execution.service.ProtectiveOrders.Role;
import com.quant.finance.execution.service.ProtectiveOrders.Settings;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProtectiveOrdersTest {

  private static BigDecimal d(String value) {
    return new BigDecimal(value);
  }

  /** SL 1%, TP 10%, the given modes; trail, activation and lock-in as given (null: not set). */
  private static Settings settings(StopMode stop, String trail, String activation, TakeProfitMode takeProfit,
                                   String lockIn) {
    return new Settings(stop, d("1"), trail == null ? null : d(trail), activation == null ? null : d(activation),
        takeProfit, d("10"), lockIn == null ? null : d(lockIn));
  }

  // long: entry 100, fixed target 110 (bar high 100 + 10%), fixed stop 99 (bar low 100 - 1%)
  private static List<Child> longPlan(Settings settings) {
    return ProtectiveOrders.plan(settings, Action.BUY, d("100"), d("110"), d("99"));
  }

  // short: entry 100, fixed target 90, fixed stop 101
  private static List<Child> shortPlan(Settings settings) {
    return ProtectiveOrders.plan(settings, Action.SELL, d("100"), d("90"), d("101"));
  }

  @Test
  void fixedStopAndTargetAreTodaysBracket() {
    List<Child> plan = longPlan(settings(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null));

    assertThat(plan).hasSize(2);
    assertThat(plan.get(0).role()).isEqualTo(Role.TAKE_PROFIT);
    assertThat(plan.get(0).type()).isEqualTo(OrderType.LMT);
    assertThat(plan.get(0).limitPrice()).isEqualByComparingTo("110");
    assertThat(plan.get(1).role()).isEqualTo(Role.STOP);
    assertThat(plan.get(1).type()).isEqualTo(OrderType.STP);
    assertThat(plan.get(1).stopPrice()).isEqualByComparingTo("99");
    assertThat(plan.get(1).adjustment()).isNull();
  }

  @Test
  void nullModesMeanFixed() {
    List<Child> plan = longPlan(new Settings(null, d("1"), null, null, null, d("10"), null));

    assertThat(plan).extracting(Child::type).containsExactly(OrderType.LMT, OrderType.STP);
  }

  @Test
  void aShortsFixedBracketIsMirrored() {
    List<Child> plan = shortPlan(settings(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null));

    assertThat(plan.get(0).limitPrice()).isEqualByComparingTo("90");
    assertThat(plan.get(1).stopPrice()).isEqualByComparingTo("101");
  }

  @Test
  void aTrailingStopIsATrailOrderWithItsPercentAndAnEstimatedStart() {
    List<Child> plan = longPlan(settings(StopMode.TRAILING, "1.5", null, TakeProfitMode.FIXED, null));

    Child stop = plan.get(1);
    assertThat(stop.type()).isEqualTo(OrderType.TRAIL);
    assertThat(stop.trailingPercent()).isEqualByComparingTo("1.5");
    assertThat(stop.stopPrice()).isNull(); // IB starts it from the market at the fill
    assertThat(stop.initialStop()).isEqualByComparingTo("98.50");
    assertThat(plan.get(0).limitPrice()).isEqualByComparingTo("110");
  }

  @Test
  void withoutItsOwnPercentTheTrailUsesTheStopLossPercent() {
    Child stop = longPlan(settings(StopMode.TRAILING, null, null, TakeProfitMode.NONE, null)).get(0);

    assertThat(stop.trailingPercent()).isEqualByComparingTo("1"); // the example: 105 -> 103.95
  }

  @Test
  void noTakeProfitLeavesOnlyTheStop() {
    List<Child> plan = longPlan(settings(StopMode.TRAILING, "1", null, TakeProfitMode.NONE, null));

    assertThat(plan).hasSize(1);
    assertThat(plan.get(0).role()).isEqualTo(Role.STOP);
  }

  @Test
  void aShortsTrailingStopStartsAboveTheEntry() {
    Child stop = shortPlan(settings(StopMode.TRAILING, "2", null, TakeProfitMode.NONE, null)).get(0);

    assertThat(stop.type()).isEqualTo(OrderType.TRAIL);
    assertThat(stop.initialStop()).isEqualByComparingTo("102.00");
  }

  @Test
  void fixedThenTrailIsAFixedStopThatBecomesATrailAtTheActivationLevel() {
    Child stop = longPlan(settings(StopMode.FIXED_THEN_TRAIL, "1", "3", TakeProfitMode.FIXED, null)).get(1);

    assertThat(stop.type()).isEqualTo(OrderType.STP);
    assertThat(stop.stopPrice()).isEqualByComparingTo("99");
    assertThat(stop.adjustment().triggerPrice()).isEqualByComparingTo("103.00");
    assertThat(stop.adjustment().stopPrice()).isEqualByComparingTo("101.97"); // 103 - 1%
    assertThat(stop.adjustment().trailingPercent()).isEqualByComparingTo("1");
  }

  @Test
  void theAdjustmentNeverMovesTheStopBelowTheFixedStop() {
    // activation +1%, trail 5%: 101 - 5% = 95.95 would be worse than the fixed 99
    Child stop = longPlan(settings(StopMode.FIXED_THEN_TRAIL, "5", "1", TakeProfitMode.FIXED, null)).get(1);

    assertThat(stop.adjustment().stopPrice()).isEqualByComparingTo("99");
  }

  @Test
  void aShortsFixedThenTrailIsMirrored() {
    Child stop = shortPlan(settings(StopMode.FIXED_THEN_TRAIL, "1", "3", TakeProfitMode.NONE, null)).get(0);

    assertThat(stop.stopPrice()).isEqualByComparingTo("101");
    assertThat(stop.adjustment().triggerPrice()).isEqualByComparingTo("97.00");
    assertThat(stop.adjustment().stopPrice()).isEqualByComparingTo("97.97"); // 97 + 1%
  }

  @Test
  void aShortsAdjustmentNeverMovesTheStopAboveTheFixedStop() {
    Child stop = shortPlan(settings(StopMode.FIXED_THEN_TRAIL, "5", "1", TakeProfitMode.NONE, null)).get(0);

    assertThat(stop.adjustment().stopPrice()).isEqualByComparingTo("101");
  }

  @Test
  void trailAfterTargetTightensTheFixedStopAtTheTargetInsteadOfSelling() {
    List<Child> plan = longPlan(settings(StopMode.FIXED, null, null, TakeProfitMode.TRAIL_AFTER_TARGET, "0.5"));

    assertThat(plan).hasSize(1); // no LMT at the target
    Child stop = plan.get(0);
    assertThat(stop.type()).isEqualTo(OrderType.STP);
    assertThat(stop.stopPrice()).isEqualByComparingTo("99");
    assertThat(stop.adjustment().triggerPrice()).isEqualByComparingTo("110.00"); // entry 100 + 10%
    assertThat(stop.adjustment().stopPrice()).isEqualByComparingTo("109.45"); // 110 - 0.5%
    assertThat(stop.adjustment().trailingPercent()).isEqualByComparingTo("0.5");
  }

  @Test
  void aShortsTrailAfterTargetIsMirrored() {
    Child stop = shortPlan(settings(StopMode.FIXED, null, null, TakeProfitMode.TRAIL_AFTER_TARGET, "0.5")).get(0);

    assertThat(stop.adjustment().triggerPrice()).isEqualByComparingTo("90.00");
    assertThat(stop.adjustment().stopPrice()).isEqualByComparingTo("90.45");
  }

  @Test
  void everyAllowedCombinationEndsWithExactlyOneStopOnTheLosingSide() {
    for (StopMode stop : StopMode.values()) {
      for (TakeProfitMode takeProfit : TakeProfitMode.values()) {
        Settings settings = settings(stop, "1", "2", takeProfit, "0.5");
        if (ProtectiveOrders.problem(settings).isPresent()) {
          continue;
        }
        for (List<Child> plan : List.of(longPlan(settings), shortPlan(settings))) {
          assertThat(plan.get(plan.size() - 1).role()).as(stop + "/" + takeProfit).isEqualTo(Role.STOP);
          assertThat(plan.stream().filter(c -> c.role() == Role.STOP)).as(stop + "/" + takeProfit).hasSize(1);
        }
        BigDecimal longStart = longPlan(settings).get(longPlan(settings).size() - 1).initialStop();
        BigDecimal shortStart = shortPlan(settings).get(shortPlan(settings).size() - 1).initialStop();
        assertThat(longStart).as(stop + "/" + takeProfit).isLessThan(d("100"));
        assertThat(shortStart).as(stop + "/" + takeProfit).isGreaterThan(d("100"));
      }
    }
  }

  @Test
  void trailAfterTargetIsRefusedWithATrailingStop() {
    assertThat(ProtectiveOrders.problem(settings(StopMode.TRAILING, "1", null, TakeProfitMode.TRAIL_AFTER_TARGET,
        "0.5"))).hasValueSatisfying(reason -> assertThat(reason).contains("FIXED stop only"));
    assertThat(ProtectiveOrders.problem(settings(StopMode.FIXED_THEN_TRAIL, "1", "2",
        TakeProfitMode.TRAIL_AFTER_TARGET, "0.5"))).isPresent();
  }

  @Test
  void settingsThatCantProtectAnEntryAreRefused() {
    assertThat(ProtectiveOrders.problem(settings(StopMode.FIXED, null, null, TakeProfitMode.TRAIL_AFTER_TARGET,
        null))).isPresent(); // no lock-in
    assertThat(ProtectiveOrders.problem(settings(StopMode.FIXED, null, null, TakeProfitMode.TRAIL_AFTER_TARGET,
        "10"))).hasValueSatisfying(reason -> assertThat(reason).contains("below the take profit"));
    assertThat(ProtectiveOrders.problem(settings(StopMode.FIXED_THEN_TRAIL, "1", null, TakeProfitMode.FIXED,
        null))).hasValueSatisfying(reason -> assertThat(reason).contains("activation"));
    assertThat(ProtectiveOrders.problem(settings(StopMode.TRAILING, "51", null, TakeProfitMode.FIXED, null)))
        .isPresent();
    assertThat(ProtectiveOrders.problem(new Settings(StopMode.FIXED, d("100"), null, null, TakeProfitMode.FIXED,
        d("10"), null))).isPresent();
    assertThat(ProtectiveOrders.problem(new Settings(StopMode.FIXED, null, null, null, TakeProfitMode.FIXED,
        d("10"), null))).isPresent();
    assertThat(ProtectiveOrders.problem(settings(StopMode.TRAILING, "1", null, TakeProfitMode.NONE, null)))
        .isEmpty();
  }

  @Test
  void refusedSettingsPlanNothing() {
    Settings bad = settings(StopMode.FIXED_THEN_TRAIL, "1", null, TakeProfitMode.FIXED, null);

    assertThatThrownBy(() -> longPlan(bad)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("activation");
  }

  @Test
  void aStopOnTheWrongSideOfTheEntryIsRefused() {
    Settings fixed = settings(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null);

    // a limit entry far below the bar: the stop from the bar low would sit above the price paid
    assertThatThrownBy(() -> ProtectiveOrders.plan(fixed, Action.BUY, d("95"), d("110"), d("99")))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("losing side");
    assertThatThrownBy(() -> ProtectiveOrders.plan(fixed, Action.SELL, d("102"), d("90"), d("101")))
        .hasMessageContaining("losing side");
  }

  @Test
  void aFixedTargetOnTheWrongSideOfTheEntryIsRefused() {
    Settings fixed = settings(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null);

    assertThatThrownBy(() -> ProtectiveOrders.plan(fixed, Action.BUY, d("111"), d("110"), d("99")))
        .hasMessageContaining("winning side");
  }

  @Test
  void missingPricesAreRefused() {
    Settings fixed = settings(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null);

    assertThatThrownBy(() -> ProtectiveOrders.plan(fixed, Action.BUY, null, d("110"), d("99")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void pricesAreOnTheTick() {
    assertThat(ProtectiveOrders.tick(d("98.505"))).isEqualByComparingTo("98.51");
    assertThat(ProtectiveOrders.tick(d("98.505")).scale()).isEqualTo(2);
    assertThat(ProtectiveOrders.tick(d("0.123456"))).isEqualByComparingTo("0.1235");
    Child stop = ProtectiveOrders.plan(settings(StopMode.FIXED, null, null, TakeProfitMode.FIXED, null), Action.BUY,
        d("0.50"), d("0.551234"), d("0.4951234")).get(1);
    assertThat(stop.stopPrice()).isEqualByComparingTo("0.4951");
  }
}
