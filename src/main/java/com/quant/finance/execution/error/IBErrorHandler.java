package com.quant.finance.execution.error;

import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.marketdata.IbMarketDataService;
import com.quant.finance.execution.service.NotificationService;
import com.quant.finance.execution.service.OrderService;
import com.quant.finance.execution.service.ProtectionGuard;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class IBErrorHandler {

  @Lazy
  @Autowired
  private IBClient ibClient;
  private final OrderService orderService;
  private final NotificationService notificationService;
  private final com.quant.finance.execution.service.AppParamService params;
  private final IbMarketDataService marketDataService;
  private final ProtectionGuard protectionGuard;

  private final AtomicBoolean connectionHealthy = new AtomicBoolean(false);
  private final AtomicBoolean reconnectInProgress = new AtomicBoolean(false);
  private final AtomicLong lastNotificationTime = new AtomicLong(0);

  private static final Set<Integer> CONNECTION_OK_CODES = Set.of(2104, 2106, 2158);
  private static final Set<Integer> INFO_CODES = Set.of(2103, 2105, 2107, 2108, 2150, 2151, 2157,
      10186);
  private static final Set<Integer> WARNING_CODES =
      Set.of(200, 201, 202, 321, 326, 399, 503, 504, 507, 1100, 1101, 1102, 2110, 10147);

  /** "Order rejected": listed among the warnings, but for a protective order it is an error. */
  private static final int ORDER_REJECTED = 201;
  /** Answers to a cancel of an order that already filled or was already cancelled: no danger to a position. */
  private static final Set<Integer> CANCEL_TOO_LATE_CODES = Set.of(161, 10147, 10148);

  private static final Set<Integer> RETRIABLE_CONNECTION_ERROR_CODES = Set.of(502, 1300);
  /** Connectivity lost (1100) or restored with market data lost (1101): IB's streams are gone. */
  private static final Set<Integer> MARKET_DATA_LOST_CODES = Set.of(502, 1100, 1101, 1300);
  /** First reconnect attempt; each failed one doubles the wait up to reconnectTriggerDelay. */
  static final long FIRST_RECONNECT_DELAY_MS = 5_000;
  private static final long DEFAULT_MAX_RECONNECT_DELAY_MS = 600_000;

  public void handleError(int orderId, long reqId, int code, String message, String advancedMsg) {

    String errorText = String.format("orderId=%d, code=%d, message=%s", orderId, code, message)
        + (advancedMsg == null || advancedMsg.isBlank() ? "" : ", advanced=" + advancedMsg);

    if (MARKET_DATA_LOST_CODES.contains(code)) {
      marketDataService.onConnectionLost("IB code " + code);
    }

    // the id of a historical-bar, live-bar or snapshot request, not an order's
    if (marketDataService.onError(orderId, code, message)) {
      return;
    }

    if (CONNECTION_OK_CODES.contains(code)) {
      handleConnectionOk();
      return;
    }

    if (INFO_CODES.contains(code)) {
      log.info("IB INFO: {}", errorText);
      return;
    }

    if (WARNING_CODES.contains(code) && code != ORDER_REJECTED) {
      Optional<OrderEntity> order = setErrorMessageToOrder(orderId, errorText);
      log.warn("IB WARNING: {}{}", errorText, order.map(o -> " · " + OrderService.describe(o)).orElse(""));
      notifyThrottled(errorText);
      return;
    }

    // --- CONNECTION ERROR ---
    if (RETRIABLE_CONNECTION_ERROR_CODES.contains(code)) {
      handleConnectionError(errorText);
      return;
    }

    Optional<OrderEntity> order = setErrorMessageToOrder(orderId, errorText);
    log.error("IB ERROR: {}{}", errorText, order.map(o -> " · " + OrderService.describe(o)).orElse(""));
    if (order.map(o -> o.getParentOrderId() != null).orElse(false) && !CANCEL_TOO_LATE_CODES.contains(code)) {
      // never throttled: a position may be left without its stop or target
      OrderEntity protective = order.get();
      notificationService.notify(String.format(
          "⚠️ PROTECTIVE ORDER PROBLEM for %s: %s %s order %d (entry %d). Check the position has its stop. %s",
          protective.getSymbol(), protective.getAction(), protective.getOrderType(), protective.getBrokerOrderId(),
          protective.getParentOrderId(), errorText));
      if (code == ORDER_REJECTED) {
        protectionGuard.onProtectiveRejected(protective, errorText);
      }
    } else {
      notifyThrottled(errorText);
    }
  }

  private void handleConnectionOk() {
    if (connectionHealthy.compareAndSet(false, true)) {
      log.info("IB connection is healthy");
    }
  }

  private void handleConnectionError(String errorText) {
    log.error("IB CONNECTION ERROR: {}", errorText);

    connectionHealthy.set(false);
    notifyThrottled(errorText);

    triggerReconnect();
  }

  private void triggerReconnect() {
    if (!reconnectInProgress.compareAndSet(false, true)) {
      log.warn("Reconnect already in progress, skipping...");
      return;
    }

    new Thread(() -> {
      try {
        long delay = Math.min(FIRST_RECONNECT_DELAY_MS, maxReconnectDelay());
        for (int attempt = 1; ; attempt++) {
          log.info("Attempting IB reconnect... (attempt {} in {} s)", attempt, delay / 1000);
          ibClient.disconnect();
          Thread.sleep(delay);
          ibClient.connect();
          if (ibClient.isConnected()) {
            log.info("IB reconnect attempt {} connected", attempt);
            return;
          }
          delay = nextReconnectDelay(delay, maxReconnectDelay());
          log.warn("IB reconnect attempt {} failed; next one in {} s", attempt, delay / 1000);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        log.warn("IB reconnect interrupted");
      } catch (Exception e) {
        log.error("Reconnect failed", e);
      } finally {
        reconnectInProgress.set(false);
      }
    }, "ib-reconnect").start();
  }

  private long maxReconnectDelay() {
    long configured = params.duration(com.quant.finance.execution.config.ExecutionParam.IB_RECONNECT_AFTER).toMillis();
    return configured > 0 ? configured : DEFAULT_MAX_RECONNECT_DELAY_MS;
  }

  /** Doubles the wait after a failed attempt, up to {@code max}. */
  static long nextReconnectDelay(long delay, long max) {
    return Math.min(delay * 2, max);
  }

  private void notifyThrottled(String message) {
    long now = System.currentTimeMillis();
    long last = lastNotificationTime.get();

    if (now - last > params.duration(com.quant.finance.execution.config.ExecutionParam.IB_ERROR_NOTIFY_COOLDOWN).toMillis()) {
      if (lastNotificationTime.compareAndSet(last, now)) {
        notificationService.notify(message);
      }
    }
  }

  private Optional<OrderEntity> setErrorMessageToOrder(int orderId, String errorText) {
    if (orderId <= 0) {
      return Optional.empty();
    }

    Optional<OrderEntity> optionalOrder = orderService.findByBrokerOrderId(orderId);

    optionalOrder.ifPresentOrElse(order -> {
      order.setErrorMessage(errorText);
      orderService.save(order);
    }, () -> log.warn("Order not found for id={}", orderId));
    return optionalOrder;
  }
}