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
import com.quant.finance.execution.model.Position;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Keeps every position the strategies open protected, and keeps exits and protective orders from both filling.
 *
 * <ul>
 *   <li>IB rejected an entry's stop: once the entry has filled, a plain stop (GTC, no parent, no OCA group, no
 *   adjustment) goes out at the same price. If that one is rejected too, the position is closed at market.</li>
 *   <li>A limit exit is sent with the protective orders still working (see StockTradeExecutor); when it fills, they
 *   are cancelled. When a protective order fills first, the working exits are cancelled.</li>
 *   <li>{@link #checkStopCoverage}, at startup and every minute: an open stock position without working stops for
 *   its whole quantity gets a backup stop at the stop price planned for the entry that opened it; one without a
 *   planned stop (a manual order sent without one) is reported on Telegram instead. This also covers what happened
 *   while the engine was not running.</li>
 * </ul>
 *
 * <p>The rejection handling, the fill handling and the check share one lock, so they never both send a backup.
 */
@Slf4j
@Service
public class ProtectionGuard {

  static final String PLACER = "protection-guard";
  private static final int CLOSE_ATTEMPTS = 3;
  private static final long CLOSE_RETRY_SECONDS = 5;

  private final OrderService orderService;
  private final PositionService positionService;
  private final PositionCloseService positionCloseService;
  private final NotificationService notificationService;
  private final ScheduledExecutorService retries;
  @Lazy
  @Autowired
  private IBClient ibClient;
  /** For the engine's IB client id: a stop listed by IB under another client was placed elsewhere (e.g. TWS). */
  @Autowired
  private com.quant.finance.execution.config.ApplicationProperties properties;

  private static final Duration UNPROTECTED_ALERT_EVERY = Duration.ofMinutes(30);
  private static final Set<OrderType> STOP_TYPES =
      EnumSet.of(OrderType.STP, OrderType.TRAIL, OrderType.STP_LMT, OrderType.TRAIL_LIMIT);

  /** When each symbol was last reported as unprotected without a planned stop to place. */
  private final Map<String, Instant> lastUnprotectedAlert = new ConcurrentHashMap<>();

  /** Entries whose stop IB rejected before they filled, to the rejected stop's id. */
  private final Map<Integer, Integer> awaitingFill = new ConcurrentHashMap<>();
  /** Plain stops sent after a rejection: if IB rejects one of these too, the position is closed. */
  private final Set<Integer> fallbackStops = ConcurrentHashMap.newKeySet();

  @Autowired
  public ProtectionGuard(OrderService orderService, PositionService positionService,
                         PositionCloseService positionCloseService, NotificationService notificationService) {
    this(orderService, positionService, positionCloseService, notificationService,
        Executors.newSingleThreadScheduledExecutor(r -> {
          Thread thread = new Thread(r, "protection-guard");
          thread.setDaemon(true);
          return thread;
        }));
  }

  ProtectionGuard(OrderService orderService, PositionService positionService,
                  PositionCloseService positionCloseService, NotificationService notificationService,
                  ScheduledExecutorService retries) {
    this.orderService = orderService;
    this.positionService = positionService;
    this.positionCloseService = positionCloseService;
    this.notificationService = notificationService;
    this.retries = retries;
  }

  /** IB rejected a protective child (a take profit or a stop) of an entry. */
  public synchronized void onProtectiveRejected(OrderEntity child, String reason) {
    log.warn("Protection guard: protective {} {} order {} of entry {} for {} rejected: {}", child.getAction(),
        child.getOrderType(), child.getBrokerOrderId(), child.getParentOrderId(), child.getSymbol(), reason);
    if (StopTrailer.PLACER.equals(child.getCreatedBy()) && child.getOrderType() == OrderType.TRAIL) {
      // the fixed stop it was to replace is still working: the position keeps that one
      log.warn("Protection guard: trailing stop {} for {} rejected; the fixed stop stays in place",
          child.getBrokerOrderId(), child.getSymbol());
      return;
    }
    if (fallbackStops.remove(child.getBrokerOrderId())) {
      closePosition(child.getSymbol(), "its backup stop " + child.getBrokerOrderId() + " was rejected too ("
          + reason + ")", 1);
      return;
    }
    if (!isStop(child)) {
      log.warn("Protection guard: {} keeps its stop; only the take profit {} is gone", child.getSymbol(),
          child.getBrokerOrderId());
      return;
    }
    OrderEntity entry = orderService.findByBrokerOrderId(child.getParentOrderId()).orElse(null);
    if (entry == null) {
      log.error("Protection guard: entry {} of rejected stop {} not found; closing {} to be safe",
          child.getParentOrderId(), child.getBrokerOrderId(), child.getSymbol());
      closePosition(child.getSymbol(), "its stop was rejected and its entry is unknown", 1);
      return;
    }
    OrderStatus status = entry.getStatus();
    if (status == OrderStatus.Filled) {
      placeBackupStop(entry, child);
    } else if (status != null && (status.isActive() || status == OrderStatus.ApiPending)) {
      awaitingFill.put(entry.getBrokerOrderId(), child.getBrokerOrderId());
      log.warn("Protection guard: entry {} for {} is {}; a backup stop goes out when it fills",
          entry.getBrokerOrderId(), entry.getSymbol(), status);
    } else {
      log.info("Protection guard: entry {} for {} is {}; nothing to protect", entry.getBrokerOrderId(),
          entry.getSymbol(), status);
    }
  }

  /** An order filled for the first time. */
  @EventListener
  public synchronized void onOrderFilled(OrderFilledEvent event) {
    OrderEntity order = orderService.findByBrokerOrderId(event.brokerOrderId()).orElse(null);
    if (order == null) {
      return;
    }
    Integer rejectedStopId = awaitingFill.remove(order.getBrokerOrderId());
    if (rejectedStopId != null) {
      log.warn("Protection guard: entry {} for {} filled without its stop {}", order.getBrokerOrderId(),
          order.getSymbol(), rejectedStopId);
      orderService.findByBrokerOrderId(rejectedStopId).ifPresentOrElse(
          stop -> placeBackupStop(order, stop),
          () -> closePosition(order.getSymbol(), "its stop " + rejectedStopId + " was rejected", 1));
      return;
    }
    if (order.getParentOrderId() != null) {
      int siblings = orderService.cancelOtherProtectiveOrders(order.getSymbol(), order.getParentOrderId(),
          order.getBrokerOrderId());
      if (siblings > 0) {
        log.info("Protection guard: protective order {} for {} filled; cancelled {} other protective order(s)",
            order.getBrokerOrderId(), order.getSymbol(), siblings);
      }
      int cancelled = orderService.cancelWorkingExits(order.getSymbol(), order.getParentOrderId());
      if (cancelled > 0) {
        log.info("Protection guard: protective order {} for {} filled; cancelled {} working exit(s)",
            order.getBrokerOrderId(), order.getSymbol(), cancelled);
      }
    } else if (order.getStopMode() == null) {
      int cancelled = orderService.cancelProtectiveOrdersOlderThan(order.getSymbol(), order.getBrokerOrderId());
      if (cancelled > 0) {
        log.info("Protection guard: exit {} for {} filled; cancelled {} protective order(s)",
            order.getBrokerOrderId(), order.getSymbol(), cancelled);
      }
    }
  }

  private void placeBackupStop(OrderEntity entry, OrderEntity rejected) {
    if (rejected.getStopLossPrice() == null || entry.getQuantity() == null) {
      closePosition(entry.getSymbol(), "its stop " + rejected.getBrokerOrderId() + " was rejected and has no price",
          1);
      return;
    }
    placeBackupStop(entry, rejected.getStopLossPrice(), rejected.getAction(), entry.getQuantity(),
        "IB rejected stop " + rejected.getBrokerOrderId());
  }

  private void placeBackupStop(OrderEntity entry, BigDecimal stopPrice, Action action, double quantity, String why) {
    if (ibClient == null || !ibClient.isConnected()) {
      notificationService.notify("🚨 " + entry.getSymbol() + " HAS NO STOP (" + why
          + ") and IB is not connected to place a backup. Close it by hand.");
      log.error("Protection guard: cannot place a backup stop for {}: IB not connected", entry.getSymbol());
      return;
    }
    OrderEntity backup = orderService.buildAndSaveBackupStop(entry, stopPrice, action, quantity);
    fallbackStops.add(backup.getBrokerOrderId());

    Order order = new Order();
    order.orderId(backup.getBrokerOrderId());
    order.action(backup.getAction());
    order.orderType(OrderType.STP);
    order.auxPrice(stopPrice.doubleValue());
    order.totalQuantity(Decimal.get(backup.getQuantity()));
    order.tif(Types.TimeInForce.GTC);
    order.outsideRth(false);
    order.transmit(true);
    ibClient.placeOrder(contract(entry.getSymbol(), entry.getContractId()), order);

    String message = String.format("⚠️ %s: %s; sent backup stop %d: %s %s STP %s GTC (entry %d)",
        entry.getSymbol(), why, backup.getBrokerOrderId(), backup.getAction(),
        Decimal.get(backup.getQuantity()), stopPrice.stripTrailingZeros().toPlainString(), entry.getBrokerOrderId());
    log.warn("Protection guard: {}", message);
    notificationService.notify(message);
  }

  /**
   * Every open stock position must have working stops (STP, TRAIL, STP_LMT, TRAIL_LIMIT on the closing side) for its
   * whole quantity. One that doesn't gets a backup stop at the stop price of the latest filled entry on its side;
   * without one, it is reported (at most every 30 minutes per symbol). A symbol with a working market exit is left
   * alone: it is being closed, and a stop placed now could fill after it and open the opposite position.
   */
  public void checkStopCoverage() {
    checkStopCoverage(List.of());
  }

  /**
   * The check, also counting the stops in {@code ibOpenOrders} (IB's list of open orders) that the engine didn't place
   * itself, such as a stop entered in TWS.
   */
  public synchronized void checkStopCoverage(List<OpenOrderReconciler.IbOpenOrder> ibOpenOrders) {
    if (ibClient == null || !ibClient.isConnected()) {
      log.debug("Stop check skipped: IB not connected");
      return;
    }
    int checked = 0;
    for (Position position : positionService.getAll()) {
      if (position.getQuantity() == null || position.getQuantity() == 0
          || !"STK".equals(position.getSecurityType())) {
        continue;
      }
      checked++;
      try {
        checkPosition(position, ibOpenOrders);
      } catch (RuntimeException e) {
        log.error("Stop check of {} failed", position.getSymbol(), e);
      }
    }
    log.debug("Stop check: {} stock position(s) checked", checked);
  }

  private void checkPosition(Position position, List<OpenOrderReconciler.IbOpenOrder> ibOpenOrders) {
    String symbol = position.getSymbol();
    double held = position.getQuantity();
    Action closing = held > 0 ? Action.SELL : Action.BUY;
    List<OrderEntity> working = orderService.findCancellableOrdersBySymbol(symbol).stream()
        .filter(o -> o.getAction() == closing)
        .toList();
    if (working.stream().anyMatch(o -> o.getParentOrderId() == null && o.getStopMode() == null
        && o.getOrderType() == OrderType.MKT)) {
      log.info("Stop check: {} {} has a working market exit; not adding a stop", symbol, held);
      return;
    }
    double covered = working.stream()
        .filter(o -> STOP_TYPES.contains(o.getOrderType()) && o.getQuantity() != null)
        .mapToDouble(OrderEntity::getQuantity)
        .sum();
    Set<Integer> known = working.stream().map(OrderEntity::getBrokerOrderId).collect(java.util.stream.Collectors.toSet());
    List<OpenOrderReconciler.IbOpenOrder> placedElsewhere = ibOpenOrders.stream()
        .filter(o -> symbol.equals(o.symbol()) && o.action() == closing && STOP_TYPES.contains(o.type())
            && (o.clientId() != ourClientId() || !known.contains(o.orderId())))
        .toList();
    if (!placedElsewhere.isEmpty()) {
      double elsewhere = placedElsewhere.stream().mapToDouble(OpenOrderReconciler.IbOpenOrder::quantity).sum();
      log.info("Stop check: {} also has {} share(s) of stops working at IB that the engine didn't place: {}", symbol,
          elsewhere, placedElsewhere);
      covered += elsewhere;
    }
    if (covered >= Math.abs(held)) {
      lastUnprotectedAlert.remove(symbol);
      return;
    }
    double missing = Math.abs(held) - covered;
    // The latest filled order that opened (or added to) the position; its planned stop, if it had one. An older
    // entry's stop is not used: its price may belong to a position that was since closed.
    Optional<OrderEntity> entry = orderService.findBySymbol(symbol).stream()
        .filter(o -> o.getParentOrderId() == null && o.getStatus() == OrderStatus.Filled
            && o.getAction() == (held > 0 ? Action.BUY : Action.SELL))
        .max(Comparator.comparing(OrderEntity::getBrokerOrderId))
        .filter(o -> o.getStopMode() != null && o.getStopLossPrice() != null);
    log.warn("Stop check: {} position {} has stops for only {} share(s); entry with a planned stop: {}", symbol, held,
        covered, entry.map(OrderService::describe).orElse("none"));
    if (entry.isPresent()) {
      placeBackupStop(entry.get(), entry.get().getStopLossPrice(), closing, missing,
          "position " + quantity(held) + " had stops for only " + quantity(covered));
      return;
    }
    Instant now = Instant.now();
    Instant last = lastUnprotectedAlert.get(symbol);
    if (last == null || !now.isBefore(last.plus(UNPROTECTED_ALERT_EVERY))) {
      lastUnprotectedAlert.put(symbol, now);
      notificationService.notify("⚠️ " + symbol + " position " + quantity(held) + " has no stop"
          + (covered > 0 ? " for " + quantity(missing) + " of its shares" : "")
          + " and no planned stop price to place one. Add a stop or close it (Trade menu / EngineUI).");
    }
  }

  private int ourClientId() {
    Integer id = properties == null ? null : properties.getClient().getGateway().getId();
    return id != null ? id : 0;
  }

  private static String quantity(double quantity) {
    return quantity == Math.rint(quantity) ? String.valueOf((long) quantity) : String.valueOf(quantity);
  }

  /** Closes the symbol's position at market; retried a few times while IB has not reported the position yet. */
  private void closePosition(String symbol, String why, int attempt) {
    try {
      String sent = positionCloseService.close(symbol, PLACER);
      log.error("Protection guard: closed {} because {}: {}", symbol, why, sent);
      notificationService.notify("🚨 " + symbol + " closed at market because " + why + ". " + sent);
    } catch (PositionCloseService.CloseRefusedException e) {
      Position position = positionService.getPositionBySymbol(symbol);
      boolean noPosition = position == null || position.getQuantity() == null || position.getQuantity() == 0;
      if (noPosition && attempt < CLOSE_ATTEMPTS) {
        log.warn("Protection guard: no {} position reported yet ({}); retrying the close in {} s (attempt {}/{})",
            symbol, e.getMessage(), CLOSE_RETRY_SECONDS, attempt + 1, CLOSE_ATTEMPTS);
        retries.schedule(() -> closePosition(symbol, why, attempt + 1), CLOSE_RETRY_SECONDS, TimeUnit.SECONDS);
        return;
      }
      log.error("Protection guard: could not close {} ({}) although {}", symbol, e.getMessage(), why);
      notificationService.notify("🚨 " + symbol + ": could not close the position (" + e.getMessage()
          + ") although " + why + ". Check it by hand.");
    } catch (RuntimeException e) {
      log.error("Protection guard: closing {} failed although {}", symbol, why, e);
      notificationService.notify("🚨 " + symbol + ": closing the position failed (" + e.getMessage()
          + ") although " + why + ". Close it by hand.");
    }
  }

  private static boolean isStop(OrderEntity child) {
    return child.getOrderType() == OrderType.STP || child.getOrderType() == OrderType.TRAIL
        || child.getOrderType() == OrderType.STP_LMT || child.getOrderType() == OrderType.TRAIL_LIMIT;
  }

  private Contract contract(String symbol, Integer conid) {
    Position position = positionService.getPositionBySymbol(symbol);
    Contract contract = new Contract();
    if (conid != null) {
      contract.conid(conid);
    }
    contract.symbol(symbol);
    contract.secType(Types.SecType.STK);
    contract.exchange("SMART");
    contract.currency(position != null && position.getCurrency() != null ? position.getCurrency() : "USD");
    return contract;
  }
}
