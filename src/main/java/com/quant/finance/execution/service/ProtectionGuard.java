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
import java.util.Map;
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
 * </ul>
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
  public void onProtectiveRejected(OrderEntity child, String reason) {
    log.warn("Protection guard: protective {} {} order {} of entry {} for {} rejected: {}", child.getAction(),
        child.getOrderType(), child.getBrokerOrderId(), child.getParentOrderId(), child.getSymbol(), reason);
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
  public void onOrderFilled(OrderFilledEvent event) {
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
    BigDecimal stopPrice = rejected.getStopLossPrice();
    if (stopPrice == null || entry.getQuantity() == null) {
      closePosition(entry.getSymbol(), "its stop " + rejected.getBrokerOrderId() + " was rejected and has no price",
          1);
      return;
    }
    if (ibClient == null || !ibClient.isConnected()) {
      notificationService.notify("🚨 " + entry.getSymbol() + " HAS NO STOP: stop " + rejected.getBrokerOrderId()
          + " was rejected and IB is not connected to place a backup. Close it by hand.");
      log.error("Protection guard: cannot place a backup stop for {}: IB not connected", entry.getSymbol());
      return;
    }
    OrderEntity backup = orderService.buildAndSaveBackupStop(entry, stopPrice, rejected.getAction());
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

    String message = String.format("⚠️ %s: IB rejected stop %d; sent backup stop %d: %s %s STP %s GTC (entry %d)",
        entry.getSymbol(), rejected.getBrokerOrderId(), backup.getBrokerOrderId(), backup.getAction(),
        Decimal.get(backup.getQuantity()), stopPrice.stripTrailingZeros().toPlainString(), entry.getBrokerOrderId());
    log.warn("Protection guard: {}", message);
    notificationService.notify(message);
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
