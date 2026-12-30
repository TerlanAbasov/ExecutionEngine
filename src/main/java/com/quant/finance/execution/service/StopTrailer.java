package com.quant.finance.execution.service;

import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.Order;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.ib.client.Types.Action;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.marketdata.LiveBarFeed;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Turns a fixed stop into a trailing stop when the price reaches the stop's trigger (FIXED_THEN_TRAIL, and
 * TRAIL_AFTER_TARGET at its target). IB's own adjustable stops did this, but IB rejected them ("Invalid value in field
 * # 6269"), so the engine does it, every 15 s:
 *
 * <ol>
 *   <li>the entry has filled and the last price reached the trigger (long: at or above it; short: at or below):
 *   a TRAIL by the planned percentage, starting at the planned price, goes out next to the fixed stop;</li>
 *   <li>once IB has accepted it (PreSubmitted or Submitted), the fixed stop is cancelled;</li>
 *   <li>if IB rejected it, the fixed stop stays and is not tried again (reported once).</li>
 * </ol>
 *
 * Both stops work for a few seconds at most; if one fills, the protection guard cancels the other.
 */
@Slf4j
@Service
public class StopTrailer {

  static final String PLACER = "stop-trailer";
  private static final Set<OrderStatus> ACCEPTED = Set.of(OrderStatus.PreSubmitted, OrderStatus.Submitted);

  private final OrderService orderService;
  private final LiveBarFeed feed;
  private final NotificationService notificationService;
  @Lazy
  @Autowired
  private IBClient ibClient;
  /** Fixed stops whose trailing replacement IB refused: left as they are, reported once. */
  private final Set<Integer> givenUp = ConcurrentHashMap.newKeySet();

  public StopTrailer(OrderService orderService, @Lazy LiveBarFeed feed, NotificationService notificationService) {
    this.orderService = orderService;
    this.feed = feed;
    this.notificationService = notificationService;
  }

  @Scheduled(initialDelayString = "${application.params.stopTrailInitialDelay:45000}",
      fixedDelayString = "${application.params.stopTrailDelay:15000}")
  public void scheduled() {
    try {
      run();
    } catch (RuntimeException e) {
      log.error("Stop trailer: run failed", e);
    }
  }

  synchronized void run() {
    if (ibClient == null || !ibClient.isConnected()) {
      return;
    }
    List<OrderEntity> stops = orderService.findStopsToTrail().stream()
        .filter(s -> !givenUp.contains(s.getBrokerOrderId()))
        .toList();
    if (stops.isEmpty()) {
      return;
    }
    Map<String, Double> prices = null;
    for (OrderEntity stop : stops) {
      Optional<OrderEntity> trail = replacementOf(stop);
      if (trail.isPresent()) {
        settle(stop, trail.get());
        continue;
      }
      OrderStatus entry = orderService.findByBrokerOrderId(stop.getParentOrderId())
          .map(OrderEntity::getStatus).orElse(null);
      if (entry != OrderStatus.Filled) {
        continue;
      }
      if (prices == null) {
        prices = feed.latestPrices(stops.stream().map(OrderEntity::getSymbol).collect(Collectors.toSet()));
      }
      Double price = prices.get(stop.getSymbol());
      if (price != null && reached(stop, price)) {
        place(stop, price);
      }
    }
  }

  /** The closing side is SELL for a long: the trigger is above; BUY for a short: below. */
  static boolean reached(OrderEntity stop, double price) {
    double trigger = stop.getTriggerPrice().doubleValue();
    return stop.getAction() == Action.SELL ? price >= trigger : price <= trigger;
  }

  private Optional<OrderEntity> replacementOf(OrderEntity stop) {
    return orderService.findBySymbol(stop.getSymbol()).stream()
        .filter(o -> PLACER.equals(o.getCreatedBy()) && o.getOrderType() == OrderType.TRAIL
            && stop.getParentOrderId().equals(o.getParentOrderId()) && o.getBrokerOrderId() > stop.getBrokerOrderId())
        .reduce((a, b) -> b);
  }

  private void settle(OrderEntity stop, OrderEntity trail) {
    OrderStatus status = trail.getStatus();
    if (status != null && ACCEPTED.contains(status)) {
      log.info("Stop trailer: trailing stop {} for {} is working; cancelling fixed stop {}", trail.getBrokerOrderId(),
          stop.getSymbol(), stop.getBrokerOrderId());
      orderService.cancelIfWorking(stop);
    } else if (status == OrderStatus.ApiPending || status == OrderStatus.PendingSubmit) {
      log.debug("Stop trailer: trailing stop {} for {} not confirmed yet", trail.getBrokerOrderId(), stop.getSymbol());
    } else if (givenUp.add(stop.getBrokerOrderId())) {
      String message = String.format("⚠️ %s: trailing stop %d was not accepted (%s); fixed stop %d at %s stays.",
          stop.getSymbol(), trail.getBrokerOrderId(), status, stop.getBrokerOrderId(), plain(stop.getStopLossPrice()));
      log.warn("Stop trailer: {}", message);
      notificationService.notify(message);
    }
  }

  private void place(OrderEntity stop, double price) {
    OrderEntity trail = orderService.buildAndSaveTrailingStop(stop);
    Order order = new Order();
    order.orderId(trail.getBrokerOrderId());
    order.action(trail.getAction().name());
    order.orderType(OrderType.TRAIL);
    order.totalQuantity(Decimal.get(trail.getQuantity()));
    order.trailingPercent(trail.getTrailingPercent().doubleValue());
    order.trailStopPrice(trail.getStopLossPrice().doubleValue());
    order.tif(Types.TimeInForce.GTC);
    order.outsideRth(false);
    order.transmit(true);
    ibClient.placeOrder(contract(stop), order);

    String message = String.format("📈 %s reached %s (trigger %s): trailing stop %d sent, %s%% from %s; fixed stop %d"
            + " is cancelled once IB accepts it.", stop.getSymbol(), plain(BigDecimal.valueOf(price)),
        plain(stop.getTriggerPrice()), trail.getBrokerOrderId(), plain(trail.getTrailingPercent()),
        plain(trail.getStopLossPrice()), stop.getBrokerOrderId());
    log.info("Stop trailer: {}", message);
    notificationService.notify(message);
  }

  private static Contract contract(OrderEntity stop) {
    Contract contract = new Contract();
    contract.symbol(stop.getSymbol());
    contract.secType("STK");
    contract.exchange("SMART");
    contract.currency("USD");
    if (stop.getContractId() != null) {
      contract.conid(stop.getContractId());
    }
    return contract;
  }

  private static String plain(BigDecimal value) {
    return value == null ? "?" : value.stripTrailingZeros().toPlainString();
  }
}
