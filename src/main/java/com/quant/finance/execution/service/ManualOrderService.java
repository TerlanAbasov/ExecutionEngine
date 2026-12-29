package com.quant.finance.execution.service;

import static com.ib.client.OrderStatus.ApiPending;

import com.ib.client.Contract;
import com.ib.client.ContractDetails;
import com.ib.client.Decimal;
import com.ib.client.Order;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.ib.client.Types.TimeInForce;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.dto.api.ManualOrderRequest;
import com.quant.finance.execution.dto.api.OrderDto;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.StrategyStatus;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.OrderRepository;
import com.quant.finance.execution.repository.StrategyRepository;
import com.quant.finance.execution.util.EngineUtil;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.math.BigDecimal;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Places a manual stock order exactly as the operator entered it: quantity, order type, prices and time in force are
 * used as given; there is no strategy sizing. With a stop-loss (and optionally a take profit) it goes out as a
 * bracket, like a strategy's entry: the order held, the take profit held, the stop last transmitting all three; the
 * entry is then protected by ProtectionGuard like any other. The order row is saved first (so the caller gets its id
 * at once), then the contract is looked up at IB and the order sent; if that fails the row is marked Inactive with
 * the reason.
 */
@Slf4j
@Service
public class ManualOrderService {

  /** A trading rule refused the order (kill switch, stopped strategy, no IB connection). Answered as 422. */
  public static class OrderRefusedException extends RuntimeException {
    public OrderRefusedException(String message) {
      super(message);
    }
  }

  static final Set<OrderType> ORDER_TYPES = EnumSet.of(OrderType.MKT, OrderType.LMT, OrderType.STP, OrderType.STP_LMT);
  static final Set<TimeInForce> TIME_IN_FORCE =
      EnumSet.of(TimeInForce.DAY, TimeInForce.GTC, TimeInForce.IOC, TimeInForce.OPG, TimeInForce.FOK);
  private static final ContextSnapshotFactory CONTEXT_SNAPSHOTS = ContextSnapshotFactory.builder().build();

  private final OrderRepository orderRepository;
  private final StrategyRepository strategyRepository;
  private final PositionService positionService;
  private final KillSwitchGuard killSwitchGuard;
  private final ContractService contractService;
  private final NotificationService notificationService;
  private final ApplicationEventPublisher eventPublisher;
  private final Tracer tracer;
  private final IBClient ibClient;
  private final OrderService orderService;

  public ManualOrderService(OrderRepository orderRepository, StrategyRepository strategyRepository,
                            PositionService positionService, KillSwitchGuard killSwitchGuard,
                            ContractService contractService, NotificationService notificationService,
                            ApplicationEventPublisher eventPublisher, Tracer tracer, @Lazy IBClient ibClient,
                            OrderService orderService) {
    this.orderRepository = orderRepository;
    this.strategyRepository = strategyRepository;
    this.positionService = positionService;
    this.killSwitchGuard = killSwitchGuard;
    this.contractService = contractService;
    this.notificationService = notificationService;
    this.eventPublisher = eventPublisher;
    this.tracer = tracer;
    this.ibClient = ibClient;
    this.orderService = orderService;
  }

  /**
   * Checks the order, saves it and starts sending it. Not one transaction on purpose: the row must be committed
   * before IB's contract answer (another thread) updates it.
   */
  public OrderDto place(ManualOrderRequest request, String user) {
    String symbol = request.symbol().trim().toUpperCase(Locale.ROOT);
    TimeInForce tif = request.tif() != null ? request.tif() : TimeInForce.DAY;
    validate(request, tif);
    if (request.protectedEntry() && reducesPosition(symbol, request.side(), request.quantity())) {
      throw badRequest("A stop-loss or take profit is only for an order that opens or adds to a position; this one "
          + "reduces the " + symbol + " position");
    }

    StrategyEntity strategy = null;
    if (StringUtils.isNotBlank(request.strategy())) {
      strategy = strategyRepository.findByName(request.strategy().trim())
          .filter(s -> s.getStatus() != StrategyStatus.DELETED)
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
              "Strategy '" + request.strategy().trim() + "' not found"));
      if (strategy.getStatus() == StrategyStatus.STOPPED && !reducesPosition(symbol, request.side(), request.quantity())) {
        throw refused(user, "Strategy '" + strategy.getName() + "' is stopped; it may only reduce positions");
      }
    }
    Optional<String> blocked = killSwitchGuard.blockingReason(strategy != null ? strategy.getName() : null, symbol);
    if (blocked.isPresent()) {
      throw refused(user, blocked.get());
    }
    if (!ibClient.isConnected()) {
      throw refused(user, "Not connected to TWS / IB Gateway");
    }

    OrderEntity order = orderRepository.save(OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .strategy(strategy)
        .symbol(symbol)
        .action(request.side())
        .status(ApiPending)
        .orderType(request.orderType())
        .quantity(request.quantity())
        .limitPrice(request.limitPrice())
        .stopLossPrice(request.protectedEntry() ? request.stopLossPrice() : request.stopPrice())
        .takeProfitPrice(request.takeProfitPrice())
        .stopMode(request.stopLossPrice() != null ? StopMode.FIXED : null)
        .takeProfitMode(request.stopLossPrice() == null ? null
            : request.takeProfitPrice() != null ? TakeProfitMode.FIXED : TakeProfitMode.NONE)
        .traceId(currentTraceId())
        .createdBy(user)
        .build());
    log.info("Manual order {}: {} {} {} {} tif={} limit={} stop={} stopLoss={} takeProfit={} strategy={} by {}",
        order.getBrokerOrderId(), request.side(), request.quantity(), symbol, request.orderType(), tif,
        request.limitPrice(), request.stopPrice(), request.stopLossPrice(), request.takeProfitPrice(),
        strategy != null ? strategy.getName() : "-", user);

    ContextSnapshot trace = CONTEXT_SNAPSHOTS.captureAll();
    contractService.requestContract(symbol, "STK")
        .thenAccept(trace.wrap(details -> send(order, details, tif)))
        .exceptionally(ex -> {
          try (ContextSnapshot.Scope scope = trace.setThreadLocals()) {
            fail(order, "Contract lookup failed for " + symbol + ": " + rootMessage(ex));
          }
          return null;
        });
    return OrderDto.of(order);
  }

  private void send(OrderEntity entity, ContractDetails details, TimeInForce tif) {
    try {
      Contract contract = details.contract();
      Order order = new Order();
      order.orderId(entity.getBrokerOrderId());
      order.action(entity.getAction());
      order.orderType(entity.getOrderType());
      order.totalQuantity(Decimal.get(entity.getQuantity()));
      order.tif(tif);
      if (entity.getLimitPrice() != null) {
        double limit = EngineUtil.snapToTick(entity.getLimitPrice().doubleValue(), details);
        order.lmtPrice(limit);
        entity.setLimitPrice(BigDecimal.valueOf(limit));
      }
      if (needsStop(entity.getOrderType()) && entity.getStopLossPrice() != null) {
        double stop = EngineUtil.snapToTick(entity.getStopLossPrice().doubleValue(), details);
        order.auxPrice(stop);
        entity.setStopLossPrice(BigDecimal.valueOf(stop));
      }
      List<ProtectiveOrders.Child> protection = protection(entity, details);
      order.transmit(protection.isEmpty());

      entity.setContractId(contract.conid());
      orderRepository.save(entity);
      ibClient.placeOrder(contract, order);

      Action closing = entity.getAction() == Action.BUY ? Action.SELL : Action.BUY;
      for (int i = 0; i < protection.size(); i++) {
        ProtectiveOrders.Child child = protection.get(i);
        OrderEntity childEntity = orderService.buildAndSaveChildOrder(entity, child, closing);
        ibClient.placeOrder(contract, StockTradeExecutor.createChildOrder(childEntity, child, order,
            i == protection.size() - 1));
      }
      if (!protection.isEmpty()) {
        log.info("Manual order {} for {} sent as a bracket: {}", entity.getBrokerOrderId(), entity.getSymbol(),
            protection);
      }
    } catch (Exception e) {
      log.error("Manual order {} could not be sent", entity.getBrokerOrderId(), e);
      fail(entity, "Could not send the order: " + e.getMessage());
    }
  }

  /** The take profit (if any) and the stop of a protected manual entry, on the tick; empty without a stop-loss. */
  private static List<ProtectiveOrders.Child> protection(OrderEntity entity, ContractDetails details) {
    if (entity.getStopMode() == null) {
      return List.of();
    }
    List<ProtectiveOrders.Child> children = new ArrayList<>();
    if (entity.getTakeProfitPrice() != null) {
      BigDecimal target = BigDecimal.valueOf(EngineUtil.snapToTick(entity.getTakeProfitPrice().doubleValue(), details));
      entity.setTakeProfitPrice(target);
      children.add(new ProtectiveOrders.Child(ProtectiveOrders.Role.TAKE_PROFIT, OrderType.LMT, target, null, null,
          null, null));
    }
    BigDecimal stop = BigDecimal.valueOf(EngineUtil.snapToTick(entity.getStopLossPrice().doubleValue(), details));
    entity.setStopLossPrice(stop);
    children.add(new ProtectiveOrders.Child(ProtectiveOrders.Role.STOP, OrderType.STP, null, stop, null, null, stop));
    return children;
  }

  private static boolean needsStop(OrderType type) {
    return type == OrderType.STP || type == OrderType.STP_LMT;
  }

  private void fail(OrderEntity order, String reason) {
    log.error("Manual order {} failed: {}", order.getBrokerOrderId(), reason);
    order.setStatus(OrderStatus.Inactive);
    order.setErrorMessage(StringUtils.abbreviate(reason, 255));
    orderRepository.save(order);
    notificationService.notify("Manual order " + order.getBrokerOrderId() + " failed: " + reason);
    eventPublisher.publishEvent(new OrderUpdatedEvent(order.getId(), order.getBrokerOrderId(), order.getSymbol(),
        order.getStatus().name()));
  }

  private static void validate(ManualOrderRequest request, TimeInForce tif) {
    if (request.side() != Action.BUY && request.side() != Action.SELL) {
      throw badRequest("side must be BUY or SELL");
    }
    if (request.quantity() % 1 != 0) {
      throw badRequest("Quantity must be a whole number of shares");
    }
    if (!ORDER_TYPES.contains(request.orderType())) {
      throw badRequest("Order type " + request.orderType() + " isn't supported here; use MKT, LMT, STP or STP_LMT");
    }
    boolean needsLimit = request.orderType() == OrderType.LMT || request.orderType() == OrderType.STP_LMT;
    boolean needsStop = request.orderType() == OrderType.STP || request.orderType() == OrderType.STP_LMT;
    if (needsLimit && request.limitPrice() == null) {
      throw badRequest("A " + request.orderType() + " order needs a limit price");
    }
    if (needsStop && request.stopPrice() == null) {
      throw badRequest("A " + request.orderType() + " order needs a stop price");
    }
    if (!needsLimit && request.limitPrice() != null) {
      throw badRequest("A " + request.orderType() + " order takes no limit price");
    }
    if (!needsStop && request.stopPrice() != null) {
      throw badRequest("A " + request.orderType() + " order takes no stop price");
    }
    if (!TIME_IN_FORCE.contains(tif)) {
      throw badRequest("Time in force " + tif + " isn't supported here; use DAY, GTC, IOC, OPG or FOK");
    }
    validateProtection(request);
  }

  /** A stop-loss below (BUY) or above (SELL) the limit and the take profit; protection only on MKT and LMT. */
  private static void validateProtection(ManualOrderRequest request) {
    if (!request.protectedEntry()) {
      return;
    }
    if (request.orderType() != OrderType.MKT && request.orderType() != OrderType.LMT) {
      throw badRequest("A stop-loss or take profit goes only with a MKT or LMT order");
    }
    if (request.stopLossPrice() == null) {
      throw badRequest("A take profit needs a stop-loss too: no position is opened without its stop");
    }
    boolean buy = request.side() == Action.BUY;
    BigDecimal stop = request.stopLossPrice();
    for (BigDecimal above : java.util.stream.Stream.of(request.limitPrice(), request.takeProfitPrice())
        .filter(java.util.Objects::nonNull).toList()) {
      if (buy ? stop.compareTo(above) >= 0 : stop.compareTo(above) <= 0) {
        throw badRequest("The stop-loss " + stop.toPlainString() + " must be " + (buy ? "below" : "above")
            + " the limit and take-profit prices for a " + request.side());
      }
    }
    if (request.limitPrice() != null && request.takeProfitPrice() != null
        && (buy ? request.takeProfitPrice().compareTo(request.limitPrice()) <= 0
            : request.takeProfitPrice().compareTo(request.limitPrice()) >= 0)) {
      throw badRequest("The take profit must be " + (buy ? "above" : "below") + " the limit price for a "
          + request.side());
    }
  }

  /** A SELL that doesn't exceed a long position, or a BUY that doesn't exceed a short one. */
  private boolean reducesPosition(String symbol, Action side, double quantity) {
    Position position = positionService.getPositionBySymbol(symbol);
    double held = position != null && position.getQuantity() != null ? position.getQuantity() : 0;
    return (side == Action.SELL && held > 0 && quantity <= held)
        || (side == Action.BUY && held < 0 && quantity <= -held);
  }

  private static OrderRefusedException refused(String user, String reason) {
    log.warn("Manual order by {} refused: {}", user, reason);
    return new OrderRefusedException(reason);
  }

  private static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private static String rootMessage(Throwable ex) {
    Throwable cause = ex;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    return cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
  }

  private String currentTraceId() {
    Span span = tracer.currentSpan();
    return span != null ? span.context().traceId() : null;
  }
}
