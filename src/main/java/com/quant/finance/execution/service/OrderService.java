package com.quant.finance.execution.service;

import static com.ib.client.OrderStatus.ApiPending;
import static com.ib.client.OrderStatus.PendingSubmit;
import static com.ib.client.OrderStatus.PreSubmitted;
import static com.ib.client.OrderStatus.Submitted;

import com.ib.client.ContractDetails;
import com.ib.client.Decimal;
import com.ib.client.OrderCancel;
import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.entity.AlertEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.OrderRepository;
import com.quant.finance.execution.util.EngineUtil;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Locale;
import java.util.Optional;
import org.springframework.context.ApplicationEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderService {
  /** created_by of orders placed from TradingView alerts. */
  public static final String ALERT_PLACER = "tradingview";

  private final OrderRepository repository;
  private final NotificationService notificationService;
  private final PositionService positionService;
  private final Tracer tracer;
  private final ApplicationEventPublisher eventPublisher;
  @Lazy
  @Autowired
  private IBClient ibClient;
  @Lazy
  @Autowired
  private CryptoTradeExecutor cryptoTradeExecutor;

  @Transactional
  public OrderEntity save(OrderEntity order) {
    return repository.save(order);
  }

  @Transactional(readOnly = true)
  public Optional<OrderEntity> findByBrokerOrderId(int brokerOrderId) {
    return repository.findByBrokerOrderId(brokerOrderId);
  }

  /** Trace id and placer of an order, for logging IB callbacks under them. */
  public record TraceContext(String traceId, String user) {
    public static final TraceContext NONE = new TraceContext("", "");
  }

  @Transactional(readOnly = true)
  public TraceContext findTraceContext(int brokerOrderId) {
    return repository.findByBrokerOrderId(brokerOrderId)
        .map(o -> new TraceContext(Objects.toString(o.getTraceId(), ""), Objects.toString(o.getCreatedBy(), "")))
        .orElse(TraceContext.NONE);
  }

  @Transactional(readOnly = true)
  public List<OrderEntity> findBySymbol(String symbol) {
    return repository.findBySymbol(symbol);
  }

  @Transactional(readOnly = true)
  public List<OrderEntity> findCancellableOrdersBySymbol(String symbol) {
    return repository.findBySymbolAndStatusIn(symbol, List.of(ApiPending, PreSubmitted, Submitted,
        PendingSubmit));
  }

  @Transactional(readOnly = true)
  public List<OrderEntity> findCancellableOrders() {
    return repository.findByStatusIn(List.of(ApiPending, PreSubmitted, Submitted,
        PendingSubmit));
  }

  @Transactional(readOnly = true)
  public Optional<OrderEntity> findByExecutionId(int executionId) {
    return repository.findByBrokerOrderId(executionId);
  }

  @Transactional(readOnly = true)
  public Integer findMaxBrokerOrderId() {
    return repository.findMaxBrokerOrderId();
  }

  public OrderEntity buildAndSaveParentOrder(AlertEntity alert, StrategyEntity strategy,
                                             ContractDetails contractDetails,
                                             Position existingPosition) {
    OrderEntity order = OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .strategy(strategy)
        .symbol(contractDetails.contract().symbol())
        .contractId(contractDetails.contract().conid())
        .action(alert.getAction())
        .status(ApiPending)
        .traceId(currentTraceId())
        .createdBy(ALERT_PLACER)
        .build();

    order.setAlert(alert);
    double existingQuantity = existingPosition != null ? existingPosition.getQuantity() : 0d;

    if (alert.getAction() == Action.BUY) {
      order.setOrderType(strategy.getBuyOrderType());
      if (strategy.getBuyOrderType() == OrderType.LMT) {
        order.setLimitPrice(alert.getClose().multiply(strategy.getBuyLimitCeiling()));
      }
    } else if (alert.getAction() == Action.SELL) {
      order.setOrderType(strategy.getSellOrderType());
      if (strategy.getSellOrderType() == OrderType.LMT) {
        order.setLimitPrice(alert.getOpen().multiply(strategy.getSellLimitFloor()));
      }
    }

    if (existingQuantity == 0) {
      order.setQuantity(calculateQuantity(strategy, alert));
      order.setTakeProfitPrice(calculateTakeProfitPrice(strategy, alert));
      order.setStopLossPrice(calculateStopLossPrice(strategy, alert));
      markAsEntry(order, strategy);
    } else {
      order.setQuantity(Math.abs(existingQuantity));
    }

    order = repository.save(order);
    logBuilt(order, strategy, existingQuantity);

    return order;
  }

  public OrderEntity buildAndSaveParentOrder(TradeCommandDto tradeCommandDto,
                                             StrategyEntity strategy,
                                             ContractDetails contractDetails,
                                             Position existingPosition) {
    OrderEntity order = OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .strategy(strategy)
        .symbol(contractDetails.contract().symbol())
        .contractId(contractDetails.contract().conid())
        .action(tradeCommandDto.getAction())
        .status(ApiPending)
        .traceId(currentTraceId())
        .createdBy(tradeCommandDto.getRequestedBy())
        .build();

    order.setAlert(null);
    double existingQuantity = existingPosition != null ? existingPosition.getQuantity() : 0d;

    if (tradeCommandDto.getAction() == Action.BUY) {
      order.setOrderType(strategy.getBuyOrderType());
      if (strategy.getBuyOrderType() == OrderType.LMT) {
        order.setLimitPrice(tradeCommandDto.getClose().multiply(strategy.getBuyLimitCeiling()));
      }
    } else if (tradeCommandDto.getAction() == Action.SELL) {
      order.setOrderType(strategy.getSellOrderType());
      if (strategy.getSellOrderType() == OrderType.LMT) {
        order.setLimitPrice(tradeCommandDto.getOpen().multiply(strategy.getSellLimitFloor()));
      }
    }

    if (existingQuantity == 0) {
      order.setQuantity(calculateQuantity(strategy, tradeCommandDto));
      order.setTakeProfitPrice(calculateTakeProfitPrice(strategy, tradeCommandDto));
      order.setStopLossPrice(calculateStopLossPrice(strategy, tradeCommandDto));
      markAsEntry(order, strategy);
    } else {
      order.setQuantity(Math.abs(existingQuantity));
    }

    order = repository.save(order);
    logBuilt(order, strategy, existingQuantity);

    return order;
  }

  private static void logBuilt(OrderEntity order, StrategyEntity strategy, double existingQuantity) {
    if (order.getStopMode() != null) {
      log.info("Order {} built: ENTRY {} {} {} {} limit={} (strategy {}, maxPositionAmount={}), bar target={} "
              + "bar stop={}, stopMode={} takeProfitMode={}", order.getBrokerOrderId(), order.getAction(),
          order.getQuantity(), order.getSymbol(), order.getOrderType(), order.getLimitPrice(), strategy.getName(),
          strategy.getMaxPositionAmount(), order.getTakeProfitPrice(), order.getStopLossPrice(), order.getStopMode(),
          order.getTakeProfitMode());
    } else {
      log.info("Order {} built: EXIT {} {} {} {} limit={} (strategy {}, position {}, sellLimitFloor={}, "
              + "buyLimitCeiling={})", order.getBrokerOrderId(), order.getAction(), order.getQuantity(),
          order.getSymbol(), order.getOrderType(), order.getLimitPrice(), strategy.getName(), existingQuantity,
          strategy.getSellLimitFloor(), strategy.getBuyLimitCeiling());
    }
  }

  /**
   * Marks an entry: it gets protective children, decided by its strategy's modes. The fixed target and stop computed
   * from the signal bar stay on it until {@link #applyProtection} replaces them with what was actually planned.
   */
  private static void markAsEntry(OrderEntity order, StrategyEntity strategy) {
    order.setStopMode(strategy.getStopMode() != null ? strategy.getStopMode() : StopMode.FIXED);
    order.setTakeProfitMode(
        strategy.getTakeProfitMode() != null ? strategy.getTakeProfitMode() : TakeProfitMode.FIXED);
  }

  /** The strategy's protective-order settings. */
  public static ProtectiveOrders.Settings protectionSettings(StrategyEntity strategy) {
    return new ProtectiveOrders.Settings(strategy.getStopMode(), strategy.getStopLossPercentage(),
        strategy.getTrailingStopPercentage(), strategy.getTrailActivationPercentage(), strategy.getTakeProfitMode(),
        strategy.getTakeProfitPercentage(), strategy.getLockInTrailingPercentage());
  }

  /**
   * Puts what will actually protect the entry on it, for people to see: the target (the LMT price, the level where
   * TRAIL_AFTER_TARGET tightens, or none) and where the stop starts.
   */
  @Transactional
  public OrderEntity applyProtection(OrderEntity entry, List<ProtectiveOrders.Child> children) {
    ProtectiveOrders.Child stop = children.get(children.size() - 1);
    BigDecimal target = children.stream()
        .filter(c -> c.role() == ProtectiveOrders.Role.TAKE_PROFIT)
        .map(ProtectiveOrders.Child::limitPrice)
        .findFirst()
        .orElse(entry.getTakeProfitMode() == TakeProfitMode.TRAIL_AFTER_TARGET && stop.adjustment() != null
            ? stop.adjustment().triggerPrice()
            : null);
    entry.setTakeProfitPrice(target);
    entry.setStopLossPrice(stop.initialStop());
    log.info("Entry {} for {} protected by {}: target={} stop starts at {}", entry.getBrokerOrderId(),
        entry.getSymbol(), children, target, stop.initialStop());
    return repository.save(entry);
  }

  /** An entry that was refused before anything went to IB: it is kept as Cancelled with the reason. */
  @Transactional
  public void markNotSent(OrderEntity order, String reason) {
    log.warn("Entry {} {} {} not sent: {}", order.getBrokerOrderId(), order.getAction(), order.getSymbol(), reason);
    order.setStatus(OrderStatus.Cancelled);
    order.setErrorMessage(truncate("Not sent: " + reason));
    repository.save(order);
  }

  /** A row the table held as working but IB no longer lists as open (see OpenOrderReconciler). */
  public void markGoneFromIb(OrderEntity order, String reason) {
    order.setStatus(OrderStatus.Cancelled);
    order.setErrorMessage(truncate(reason));
    repository.save(order);
    eventPublisher.publishEvent(new OrderUpdatedEvent(order.getId(), order.getBrokerOrderId(), order.getSymbol(),
        order.getStatus().name()));
  }

  private static String truncate(String text) {
    return text.length() <= 250 ? text : text.substring(0, 250);
  }

  /** A protective child of {@code parentOrder} as planned: a take profit (LMT) or the stop (STP or TRAIL). */
  public OrderEntity buildAndSaveChildOrder(OrderEntity parentOrder, ProtectiveOrders.Child child, Action action) {
    OrderEntity orderEntity = OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .alert(parentOrder.getAlert())
        .strategy(parentOrder.getStrategy())
        .symbol(parentOrder.getSymbol())
        .contractId(parentOrder.getContractId())
        .action(action)
        .quantity(parentOrder.getQuantity())
        .status(ApiPending)
        .orderType(child.type())
        .parentOrderId(parentOrder.getBrokerOrderId())
        .traceId(parentOrder.getTraceId())
        .createdBy(parentOrder.getCreatedBy())
        .stopMode(parentOrder.getStopMode())
        .takeProfitMode(parentOrder.getTakeProfitMode())
        .build();

    if (child.role() == ProtectiveOrders.Role.TAKE_PROFIT) {
      orderEntity.setTakeProfitPrice(child.limitPrice());
    } else {
      orderEntity.setStopLossPrice(child.initialStop());
      orderEntity.setTrailingPercent(child.trailingPercent());
      if (child.adjustment() != null) {
        orderEntity.setTriggerPrice(child.adjustment().triggerPrice());
        orderEntity.setAdjustedStopPrice(child.adjustment().stopPrice());
        orderEntity.setAdjustedTrailingPercent(child.adjustment().trailingPercent());
      }
    }

    return repository.save(orderEntity);
  }

  /**
   * Cancels the symbol's working protective orders (the take-profit and stop children of earlier entries). Called
   * before a strategy's exit order, so a leftover stop or target can't fill after the position is closed and open
   * the opposite position.
   *
   * @return how many cancels were sent
   */
  @Transactional
  public int cancelProtectiveOrders(String symbol) {
    return cancelProtectiveOrdersOlderThan(symbol, Integer.MAX_VALUE);
  }

  /**
   * Cancels the symbol's working protective orders of entries sent before order {@code brokerOrderId} (ids only
   * grow): an exit that filled closes those positions, not one opened after it.
   *
   * @return how many cancels were sent
   */
  @Transactional
  public int cancelProtectiveOrdersOlderThan(String symbol, int brokerOrderId) {
    List<OrderEntity> protective = findCancellableOrdersBySymbol(symbol).stream()
        .filter(o -> o.getParentOrderId() != null && o.getParentOrderId() < brokerOrderId)
        .toList();
    log.info("Cancelling {} protective order(s) of {} sent before {}: {}", protective.size(), symbol, brokerOrderId,
        protective.stream().map(OrderEntity::getBrokerOrderId).toList());
    protective.forEach(this::cancelIfIsActive);
    return protective.size();
  }

  /**
   * Cancels the symbol's working exits (no parent, no stop mode) sent after entry {@code entryBrokerOrderId}: a
   * protective order of that entry filled, so the position is closed and an exit filling now would open the
   * opposite one.
   *
   * @return how many cancels were sent
   */
  @Transactional
  public int cancelWorkingExits(String symbol, int entryBrokerOrderId) {
    List<OrderEntity> exits = findCancellableOrdersBySymbol(symbol).stream()
        .filter(o -> o.getParentOrderId() == null && o.getStopMode() == null
            && o.getBrokerOrderId() > entryBrokerOrderId)
        .toList();
    log.info("Cancelling {} working exit(s) of {} sent after entry {}: {}", exits.size(), symbol, entryBrokerOrderId,
        exits.stream().map(OrderEntity::getBrokerOrderId).toList());
    exits.forEach(this::cancelIfIsActive);
    return exits.size();
  }

  /**
   * A plain stop protecting {@code quantity} of what {@code entry} opened (replacing a rejected stop, or covering a
   * position the stop check found without one), kept as a child of the entry so an exit cancels it like the stop it
   * replaces.
   */
  @Transactional
  public OrderEntity buildAndSaveBackupStop(OrderEntity entry, BigDecimal stopPrice, Action action, double quantity) {
    OrderEntity order = OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .alert(entry.getAlert())
        .strategy(entry.getStrategy())
        .symbol(entry.getSymbol())
        .contractId(entry.getContractId())
        .action(action)
        .quantity(quantity)
        .status(ApiPending)
        .orderType(OrderType.STP)
        .parentOrderId(entry.getBrokerOrderId())
        .stopLossPrice(stopPrice)
        .traceId(entry.getTraceId())
        .createdBy(ProtectionGuard.PLACER)
        .stopMode(entry.getStopMode())
        .takeProfitMode(entry.getTakeProfitMode())
        .build();
    return repository.save(order);
  }

  /**
   * The trailing stop that replaces {@code stop} once the price reached its trigger: TRAIL by the planned percentage,
   * starting at the planned price, for the same quantity, recorded under the same entry.
   */
  @Transactional
  public OrderEntity buildAndSaveTrailingStop(OrderEntity stop) {
    OrderEntity order = OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .alert(stop.getAlert())
        .strategy(stop.getStrategy())
        .symbol(stop.getSymbol())
        .contractId(stop.getContractId())
        .action(stop.getAction())
        .quantity(stop.getQuantity())
        .status(ApiPending)
        .orderType(OrderType.TRAIL)
        .parentOrderId(stop.getParentOrderId())
        .stopLossPrice(stop.getAdjustedStopPrice())
        .trailingPercent(stop.getAdjustedTrailingPercent())
        .traceId(stop.getTraceId())
        .createdBy(StopTrailer.PLACER)
        .stopMode(stop.getStopMode())
        .takeProfitMode(stop.getTakeProfitMode())
        .build();
    return repository.save(order);
  }

  /**
   * A take-profit sent again by the stop trailer: IB cancels the bracket's take-profit together with the fixed stop
   * (they share an OCA group), so once the trailing stop works the target goes out again on its own, at the same
   * price, for the trailing stop's quantity, recorded under the same entry.
   */
  @Transactional
  public OrderEntity buildAndSaveRestoredTakeProfit(OrderEntity original, OrderEntity trail) {
    OrderEntity order = OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .alert(original.getAlert())
        .strategy(original.getStrategy())
        .symbol(original.getSymbol())
        .contractId(original.getContractId())
        .action(original.getAction())
        .quantity(trail.getQuantity())
        .status(ApiPending)
        .orderType(OrderType.LMT)
        .parentOrderId(original.getParentOrderId())
        .takeProfitPrice(original.getTakeProfitPrice())
        .traceId(original.getTraceId())
        .createdBy(StopTrailer.PLACER)
        .stopMode(original.getStopMode())
        .takeProfitMode(original.getTakeProfitMode())
        .build();
    return repository.save(order);
  }

  /** Working fixed stops planned to turn into trailing stops at a price (see {@link StopTrailer}). */
  @Transactional(readOnly = true)
  public List<OrderEntity> findStopsToTrail() {
    return findCancellableOrders().stream()
        .filter(o -> o.getOrderType() == OrderType.STP && o.getParentOrderId() != null
            && o.getTriggerPrice() != null && o.getAdjustedTrailingPercent() != null
            && o.getAdjustedStopPrice() != null)
        .toList();
  }

  /**
   * Cancels the other working protective orders of {@code entryBrokerOrderId} once one of them ({@code filledId})
   * filled. IB's OCA group covers the bracket's own children, but not a backup stop or trailing stop sent later,
   * which would otherwise stay working on a flat position and could open the opposite one.
   *
   * @return how many cancels were sent
   */
  @Transactional
  public int cancelOtherProtectiveOrders(String symbol, int entryBrokerOrderId, int filledId) {
    List<OrderEntity> others = findCancellableOrdersBySymbol(symbol).stream()
        .filter(o -> o.getParentOrderId() != null && o.getParentOrderId() == entryBrokerOrderId
            && o.getBrokerOrderId() != filledId)
        .toList();
    if (!others.isEmpty()) {
      log.info("Protective order {} of entry {} for {} filled: cancelling its other protective order(s) {}", filledId,
          entryBrokerOrderId, symbol, others.stream().map(OrderEntity::getBrokerOrderId).toList());
      others.forEach(this::cancelIfIsActive);
    }
    return others.size();
  }

  /** Sends IB a cancel for {@code order} if it is still working. */
  public void cancelIfWorking(OrderEntity order) {
    cancelIfIsActive(order);
  }

  /** A trailing stop's current price as IB reported it; saved only when it changed. */
  @Transactional
  public void recordReportedStop(int brokerOrderId, double stopPrice) {
    if (!(stopPrice > 0) || stopPrice == Double.MAX_VALUE || Double.isNaN(stopPrice)) {
      return;
    }
    repository.findByBrokerOrderId(brokerOrderId)
        .filter(o -> o.getParentOrderId() != null)
        .ifPresent(order -> {
          BigDecimal reported = BigDecimal.valueOf(stopPrice).setScale(4, java.math.RoundingMode.HALF_UP);
          if (order.getReportedStopPrice() == null || order.getReportedStopPrice().compareTo(reported) != 0) {
            order.setReportedStopPrice(reported);
            repository.save(order);
          }
        });
  }

  /**
   * A market order closing a whole position, attributed to the strategy of the symbol's latest order when there is
   * one. Not a bracket: no take-profit or stop-loss.
   */
  @Transactional
  public OrderEntity buildAndSaveCloseOrder(Position position, Action action, String requestedBy) {
    OrderEntity order = OrderEntity.builder()
        .brokerOrderId(IBClient.getNextOrderId())
        .strategy(repository.findFirstBySymbolAndStrategyIsNotNullOrderByCreatedAtDesc(position.getSymbol())
            .map(OrderEntity::getStrategy)
            .orElse(null))
        .symbol(position.getSymbol())
        .contractId(position.getContractId())
        .action(action)
        .status(ApiPending)
        .orderType(OrderType.MKT)
        .quantity(Math.abs(position.getQuantity()))
        .traceId(currentTraceId())
        .createdBy(requestedBy)
        .build();
    return repository.save(order);
  }

  private String currentTraceId() {
    Span span = tracer.currentSpan();
    return span != null ? span.context().traceId() : null;
  }

  private double calculateQuantity(StrategyEntity strategy, AlertEntity alert) {
    double quantity = strategy.getMaxPositionAmount().doubleValue() / alert.getHigh().doubleValue();

    return Math.floor(quantity);
  }

  private double calculateQuantity(StrategyEntity strategy, TradeCommandDto tradeCommandDto) {
    double quantity =
        strategy.getMaxPositionAmount().doubleValue() / tradeCommandDto.getHigh().doubleValue();

    return Math.floor(quantity);
  }

  private BigDecimal calculateTakeProfitPrice(StrategyEntity strategy,
                                              AlertEntity alert) {
    if (alert.getAction() == Action.SELL) {
      BigDecimal percentageValue =
          (alert.getLow().multiply(strategy.getTakeProfitPercentage()))
              .divide(BigDecimal.valueOf(100));

      return alert.getLow().subtract(percentageValue);
    }

    BigDecimal percentageValue =
        (alert.getHigh().multiply(strategy.getTakeProfitPercentage()))
            .divide(BigDecimal.valueOf(100));

    BigDecimal limitPrice = alert.getHigh().add(percentageValue);

    //todo optimize with ATR
    return limitPrice;
  }

  private BigDecimal calculateTakeProfitPrice(StrategyEntity strategy,
                                              TradeCommandDto commandDto) {
    if (commandDto.getAction() == Action.SELL) {
      BigDecimal percentageValue =
          (commandDto.getLow().multiply(strategy.getTakeProfitPercentage()))
              .divide(BigDecimal.valueOf(100));

      return commandDto.getLow().subtract(percentageValue);
    }

    BigDecimal percentageValue =
        (commandDto.getHigh().multiply(strategy.getTakeProfitPercentage()))
            .divide(BigDecimal.valueOf(100));

    BigDecimal limitPrice = commandDto.getHigh().add(percentageValue);

    //todo optimize with ATR
    return limitPrice;
  }

  private BigDecimal calculateStopLossPrice(StrategyEntity strategy,
                                            AlertEntity alert) {
    if (alert.getAction() == Action.SELL) {
      BigDecimal percentageValue =
          (alert.getHigh().multiply(strategy.getStopLossPercentage()))
              .divide(BigDecimal.valueOf(100));

      return alert.getHigh().add(percentageValue);
    }

    BigDecimal percentageValue =
        (alert.getLow().multiply(strategy.getStopLossPercentage()))
            .divide(BigDecimal.valueOf(100));

    BigDecimal stopPrice = alert.getLow().subtract(percentageValue);

    //todo optimize with ATR
    return stopPrice;
  }

  private BigDecimal calculateStopLossPrice(StrategyEntity strategy,
                                            TradeCommandDto commandDto) {
    if (commandDto.getAction() == Action.SELL) {
      BigDecimal percentageValue =
          (commandDto.getHigh().multiply(strategy.getStopLossPercentage()))
              .divide(BigDecimal.valueOf(100));

      return commandDto.getHigh().add(percentageValue);
    }

    BigDecimal percentageValue =
        (commandDto.getLow().multiply(strategy.getStopLossPercentage()))
            .divide(BigDecimal.valueOf(100));

    BigDecimal stopPrice = commandDto.getLow().subtract(percentageValue);

    //todo optimize with ATR
    return stopPrice;
  }

  public void orderStatus(int orderId, String status, Decimal filled, Decimal remaining,
                          double avgFillPrice, long l, int i1, double v1, int i2, String s1,
                          double v2) {
    String message = String.format(
        "ORDER STATUS. orderId=%d, status=%s, filled=%d, remaining=%d, avgPrice=%f", orderId,
        status, filled.longValue(), remaining.longValue(), avgFillPrice);

    try {
      Optional<OrderEntity> order = repository.findByBrokerOrderId(orderId);
      log.info("{} · {}", message, order.map(OrderService::describe).orElse("unknown order"));
      // IB repeats Filled several times: ask for the positions once per order (each request clears and refills them)
      if (status.equals(OrderStatus.Filled.name())
          && order.map(o -> o.getStatus() != OrderStatus.Filled).orElse(true)) {
        positionService.syncronizePositions();
      }

      if (order.isPresent()) {
        OrderEntity orderEntity = order.get();
        boolean wasFilled = orderEntity.getStatus() == OrderStatus.Filled; // IB repeats Filled
        if (orderEntity.getStatus() != OrderStatus.get(status)) {
          log.info("Order {} ({}) status {} -> {}", orderId, describe(orderEntity), orderEntity.getStatus(), status);
        }
        orderEntity.setStatus(OrderStatus.get(status));
        setDateTimes(orderEntity, status);
        repository.save(orderEntity);
        if (!wasFilled && orderEntity.getStatus() == OrderStatus.Filled) {
          notificationService.notify(orderEntity.getParentOrderId() != null
              ? protectiveFillMessage(orderEntity, avgFillPrice) : fillMessage(orderEntity, avgFillPrice));
        }
        eventPublisher.publishEvent(new OrderUpdatedEvent(orderEntity.getId(), orderEntity.getBrokerOrderId(),
            orderEntity.getSymbol(), orderEntity.getStatus().name()));
        if (!wasFilled && orderEntity.getStatus() == OrderStatus.Filled) {
          log.info("Order {} ({}) filled at {}", orderId, describe(orderEntity), avgFillPrice);
          eventPublisher.publishEvent(new OrderFilledEvent(orderId));
        }
        cryptoTradeExecutor.onOrderFilled(orderEntity);
      } else {
        String errorMessage = String.format("Order not found with id=%d", orderId);
        log.error(errorMessage);
        //notificationService.notify(errorMessage);
      }
    } catch (Exception e) {
      log.error(e.getMessage(), e);
      notificationService.notify(e.getMessage());
    }
  }

  /**
   * "ENTRY BUY 115 SNDK MKT", "EXIT SELL 115 SNDK LMT 86.44", "STOP of 1011363561 SELL 115 SNDK STP 77.37" or
   * "TAKE_PROFIT of ... LMT 95.27": what an order is, for logs.
   */
  public static String describe(OrderEntity order) {
    String role = order.getParentOrderId() != null
        ? (order.getOrderType() == OrderType.LMT ? "TAKE_PROFIT" : "STOP") + " of " + order.getParentOrderId()
        : order.getStopMode() != null ? "ENTRY" : "EXIT";
    BigDecimal price = order.getParentOrderId() != null
        ? (order.getOrderType() == OrderType.LMT ? order.getTakeProfitPrice() : order.getStopLossPrice())
        : order.getLimitPrice();
    return String.format("%s %s %s %s %s%s%s", role, order.getAction(),
        order.getQuantity() == null ? "?" : String.valueOf(order.getQuantity().longValue()), order.getSymbol(),
        order.getOrderType(), price == null ? "" : " " + price.stripTrailingZeros().toPlainString(),
        strategyName(order).map(name -> " (" + name + ")").orElse(""));
  }

  /** The order's strategy name when it is loaded: IB callbacks run outside a session, where the lazy one isn't. */
  static Optional<String> strategyName(OrderEntity order) {
    StrategyEntity strategy = order.getStrategy();
    return strategy != null && org.hibernate.Hibernate.isInitialized(strategy)
        ? Optional.ofNullable(strategy.getName())
        : Optional.empty();
  }

  /** "📥 Entry filled: SELL 118 SNDK at 83.63 (kalman_trend), order 1011363727": one line per filled entry or exit. */
  static String fillMessage(OrderEntity order, double avgFillPrice) {
    boolean entry = order.getStopMode() != null;
    return String.format(Locale.ROOT, "%s filled: %s %s %s at %s%s, order %d", entry ? "📥 Entry" : "📤 Exit",
        order.getAction(), order.getQuantity() == null ? "?" : String.valueOf(order.getQuantity().longValue()),
        order.getSymbol(), BigDecimal.valueOf(avgFillPrice).setScale(4, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString(),
        strategyName(order).map(name -> " (" + name + ")").orElse(""), order.getBrokerOrderId());
  }

  /** "🛑 Stop filled ..." or "🎯 Take profit filled ..." for a protective child that filled. */
  static String protectiveFillMessage(OrderEntity order, double avgFillPrice) {
    boolean takeProfit = order.getOrderType() == OrderType.LMT;
    String kind = takeProfit ? "🎯 Take profit" : order.getOrderType() == OrderType.TRAIL || order.getTriggerPrice() != null
        ? "🛑 Trailing stop" : "🛑 Stop";
    String detail = order.getTrailingPercent() != null
        ? " (trail " + order.getTrailingPercent().stripTrailingZeros().toPlainString() + "%)"
        : order.getTriggerPrice() != null ? " (trails after " + order.getTriggerPrice().stripTrailingZeros().toPlainString() + ")" : "";
    String strategy = strategyName(order).map(name -> " · " + name).orElse("");
    return String.format("%s filled: %s %s %s at %.4f%s%s, order %d", kind, order.getAction(),
        order.getQuantity() == null ? "?" : String.valueOf(order.getQuantity().longValue()), order.getSymbol(),
        avgFillPrice, detail, strategy, order.getBrokerOrderId());
  }

  private void setDateTimes(OrderEntity order, String status) {
    if (OrderStatus.get(status) == PreSubmitted ||
        OrderStatus.get(status) == Submitted) {
      order.setSubmittedAt(LocalDateTime.now());
    } else if (OrderStatus.get(status) == OrderStatus.Filled) {
      order.setFilledAt(LocalDateTime.now());
    }
  }

  @Transactional
  public void cancelOrderBy(String identifier) {
    if (EngineUtil.isDigit(identifier)) {
      cancelOrderById(Integer.parseInt(identifier));
    } else {
      cancelOrderBySymbol(identifier);
    }
  }

  @Transactional
  private void cancelOrderById(int orderId) {
    Optional<OrderEntity> order = findByBrokerOrderId(orderId);
    if (order.isPresent()) {
      cancelIfIsActive(order.get());
    }
  }

  @Transactional
  private void cancelOrderBySymbol(String symbol) {
    findCancellableOrdersBySymbol(symbol).forEach(this::cancelIfIsActive);
  }

  @Transactional
  public void cancelOpenOrders() {
    findCancellableOrders().forEach(this::cancelIfIsActive);
  }

  /** Cancels the active orders of one strategy; returns how many cancels were sent. */
  @Transactional
  public int cancelOpenOrdersOfStrategy(String strategyName) {
    List<OrderEntity> orders = findCancellableOrders().stream()
        .filter(o -> o.getStrategy() != null && o.getStrategy().getName().equalsIgnoreCase(strategyName))
        .toList();
    orders.forEach(this::cancelIfIsActive);
    return orders.size();
  }

  /**
   * Cancels {@code strategy}'s entries for {@code symbol} that are still working with nothing filled, before a newer
   * signal for the same symbol goes out: the newer signal replaces them, and a queue of stale entries must never all
   * fill at once. IB cancels a cancelled entry's protective children with it. A partly filled entry is left alone
   * (its position needs its stop).
   *
   * @return how many were cancelled
   */
  @Transactional
  public int cancelUnfilledEntries(String symbol, StrategyEntity strategy) {
    List<OrderEntity> stale = findCancellableOrdersBySymbol(symbol).stream()
        .filter(o -> o.getParentOrderId() == null && o.getStopMode() != null)
        .filter(o -> o.getStrategy() != null && java.util.Objects.equals(o.getStrategy().getId(), strategy.getId()))
        .filter(o -> o.getExecutions().isEmpty())
        .toList();
    if (!stale.isEmpty()) {
      log.info("New signal for {} ({}): cancelling {} unfilled earlier entr{}: {}", symbol, strategy.getName(),
          stale.size(), stale.size() == 1 ? "y" : "ies", stale.stream().map(OrderService::describe).toList());
      stale.forEach(this::cancelIfIsActive);
    }
    return stale.size();
  }

  private void cancelIfIsActive(OrderEntity order) {
    if (order.getStatus().isActive() || order.getStatus() == OrderStatus.ApiPending) {
      log.info("Cancelling order with id={}, status={} ({})", order.getBrokerOrderId(),
          order.getStatus(), describe(order));
      ibClient.cancelOrder(order.getBrokerOrderId(), new OrderCancel());
    } else {
      log.info("Unable to cancel order with id={}, status={}", order.getBrokerOrderId(),
          order.getStatus());
    }
  }

}
