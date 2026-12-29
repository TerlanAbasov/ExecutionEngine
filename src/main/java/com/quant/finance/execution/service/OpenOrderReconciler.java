package com.quant.finance.execution.service;

import com.ib.client.Contract;
import com.ib.client.Order;
import com.ib.client.OrderState;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.entity.OrderEntity;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Keeps the order table in step with what is really working at IB, and runs the stop check against it.
 *
 * <p>{@link #refresh()} (every minute) asks IB for all open orders, of every client and TWS. When IB's list ends:
 * <ol>
 *   <li>a row the table holds as working (ApiPending, PendingSubmit, PreSubmitted, Submitted) that IB did not list in
 *   {@value #MISSES_TO_CLOSE} snapshots in a row is marked Cancelled with the reason. Such rows come from orders that
 *   expired or were cancelled while the engine was not listening (a DAY stop over the weekend), and made a position
 *   look protected when it wasn't. Two misses, not one: a list can end early when another open-orders request
 *   overlaps, and a just-sent order may not be listed yet (rows changed in the last {@link #GRACE} are left alone).</li>
 *   <li>the stop check runs, also counting the stops working at IB the engine didn't place (e.g. from TWS).</li>
 * </ol>
 * Both run on a thread of their own, not IB's reader thread.
 */
@Slf4j
@Component
public class OpenOrderReconciler {

  static final int MISSES_TO_CLOSE = 2;
  static final Duration GRACE = Duration.ofMinutes(2);
  private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(2);
  private static final Set<OrderStatus> WORKING =
      EnumSet.of(OrderStatus.ApiPending, OrderStatus.PendingSubmit, OrderStatus.PreSubmitted, OrderStatus.Submitted);

  /** An order IB lists as open. */
  public record IbOpenOrder(int orderId, int clientId, String symbol, Action action, OrderType type, double quantity,
                            String status) {
  }

  private final OrderService orderService;
  private final ProtectionGuard protectionGuard;
  private final NotificationService notificationService;
  private final ApplicationProperties properties;
  private final ExecutorService worker;
  private final Clock clock;
  @Autowired
  @Lazy
  private IBClient ibClient;

  private final Object lock = new Object();
  private boolean collecting;
  private Instant requestedAt;
  private final List<IbOpenOrder> buffer = new ArrayList<>();
  /** Working rows missing from IB's lists, by broker order id, to how many lists in a row missed them. */
  private final Map<Integer, Integer> misses = new HashMap<>();

  @Autowired
  public OpenOrderReconciler(OrderService orderService, ProtectionGuard protectionGuard,
                             NotificationService notificationService, ApplicationProperties properties) {
    this(orderService, protectionGuard, notificationService, properties,
        Executors.newSingleThreadExecutor(r -> new Thread(r, "open-order-reconciler")), Clock.systemDefaultZone());
  }

  OpenOrderReconciler(OrderService orderService, ProtectionGuard protectionGuard,
                      NotificationService notificationService, ApplicationProperties properties,
                      ExecutorService worker, Clock clock) {
    this.orderService = orderService;
    this.protectionGuard = protectionGuard;
    this.notificationService = notificationService;
    this.properties = properties;
    this.worker = worker;
    this.clock = clock;
  }

  @PreDestroy
  void stop() {
    worker.shutdownNow();
  }

  /** Asks IB for all open orders; the reconciling and the stop check follow when the list ends. */
  public void refresh() {
    if (ibClient == null || !ibClient.isConnected()) {
      log.debug("Open-order refresh skipped: IB not connected");
      return;
    }
    synchronized (lock) {
      if (collecting && clock.instant().isBefore(requestedAt.plus(REQUEST_TIMEOUT))) {
        log.debug("Open-order refresh skipped: the last request (at {}) hasn't ended yet", requestedAt);
        return;
      }
      if (collecting) {
        log.warn("IB never ended the open-order list requested at {}; asking again", requestedAt);
      }
      collecting = true;
      requestedAt = clock.instant();
      buffer.clear();
    }
    ibClient.requestAllOpenOrders();
  }

  /** From EWrapper.openOrder: kept while a list is being collected, when the order is still working. */
  public void onOpenOrder(int orderId, Contract contract, Order order, OrderState state) {
    OrderStatus status = state.status();
    if (!WORKING.contains(status) && status != OrderStatus.PendingCancel) {
      return;
    }
    IbOpenOrder open = new IbOpenOrder(orderId, order.clientId(), contract.symbol(), order.action(),
        order.orderType(), order.totalQuantity() == null ? 0 : order.totalQuantity().value().doubleValue(),
        String.valueOf(status));
    synchronized (lock) {
      if (collecting) {
        buffer.add(open);
      }
    }
  }

  /** From EWrapper.openOrderEnd: hands the list to the worker. */
  public void onOpenOrderEnd() {
    List<IbOpenOrder> snapshot;
    Instant askedAt;
    synchronized (lock) {
      if (!collecting) {
        return; // the end of someone else's request (e.g. /openorders)
      }
      collecting = false;
      snapshot = List.copyOf(buffer);
      askedAt = requestedAt;
      buffer.clear();
    }
    worker.submit(() -> {
      try {
        reconcile(snapshot, askedAt);
      } catch (RuntimeException e) {
        log.error("Reconciling open orders failed", e);
      }
      try {
        protectionGuard.checkStopCoverage(snapshot);
      } catch (RuntimeException e) {
        log.error("Stop check failed", e);
      }
    });
  }

  void reconcile(List<IbOpenOrder> snapshot, Instant askedAt) {
    Integer configured = properties.getClient().getGateway().getId();
    int ourClient = configured != null ? configured : 0;
    Set<Integer> listed = snapshot.stream()
        .filter(o -> o.clientId() == ourClient)
        .map(IbOpenOrder::orderId)
        .collect(Collectors.toSet());
    LocalDateTime changedBefore = LocalDateTime.ofInstant(askedAt.minus(GRACE), ZoneId.systemDefault());
    List<OrderEntity> working = orderService.findCancellableOrders();
    log.info("Open orders: IB lists {} ({} of ours), the table holds {} as working", snapshot.size(), listed.size(),
        working.size());

    List<String> closed = new ArrayList<>();
    Set<Integer> stillMissing = new java.util.HashSet<>();
    for (OrderEntity row : working) {
      int id = row.getBrokerOrderId();
      if (listed.contains(id)) {
        continue;
      }
      LocalDateTime changed = row.getUpdatedAt() != null ? row.getUpdatedAt() : row.getCreatedAt();
      if (changed != null && changed.isAfter(changedBefore)) {
        continue; // just sent or just changed: IB may not list it yet
      }
      int count;
      synchronized (lock) {
        count = misses.merge(id, 1, Integer::sum);
      }
      if (count < MISSES_TO_CLOSE) {
        log.info("Order {} ({}) is {} here but not open at IB; closing it if the next list misses it too", id,
            OrderService.describe(row), row.getStatus());
        stillMissing.add(id);
        continue;
      }
      String reason = "Not open at IB any more (expired or cancelled while the engine wasn't listening); was "
          + row.getStatus();
      log.warn("Order {} ({}) marked Cancelled: {}", id, OrderService.describe(row), reason);
      orderService.markGoneFromIb(row, reason);
      closed.add(id + " " + OrderService.describe(row));
    }
    synchronized (lock) {
      misses.keySet().retainAll(stillMissing);
    }
    if (!closed.isEmpty()) {
      notificationService.notify("🧹 " + closed.size() + " order(s) were working in the engine but are not open at "
          + "IB; marked Cancelled:\n" + String.join("\n", closed.subList(0, Math.min(20, closed.size())))
          + (closed.size() > 20 ? "\n… and " + (closed.size() - 20) + " more (see the log)" : ""));
    }
  }

  boolean isCollecting() {
    synchronized (lock) {
      return collecting;
    }
  }
}
