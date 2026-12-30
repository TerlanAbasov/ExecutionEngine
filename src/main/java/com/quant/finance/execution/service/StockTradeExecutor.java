package com.quant.finance.execution.service;

import com.ib.client.Contract;
import com.ib.client.ContractDetails;
import com.ib.client.Decimal;
import com.ib.client.Order;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.entity.AlertEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.AlertState;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.OrderRepository;
import com.quant.finance.execution.util.EngineUtil;
import java.math.BigDecimal;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class StockTradeExecutor implements TradeExecutor {
  private final OrderRepository repository;
  private final OrderService orderService;
  private final NotificationService notificationService;
  private final EWrapperImpl eWrapper;
  private final AlertService alertService;
  private final StrategyService strategyService;
  @Lazy
  @Autowired
  private IBClient ibClient;

  @Override
  public boolean supports(Types.SecType secType) {
    return secType != Types.SecType.CRYPTO;
  }

  @Override
  @Transactional
  public void trade(AlertEntity alert,
                    StrategyEntity strategy,
                    ContractDetails contractDetails,
                    Position existingPosition) {
    try {
      OrderEntity parentOrderEntity =
          orderService.buildAndSaveParentOrder(alert, strategy, contractDetails, existingPosition);
      place(parentOrderEntity, strategy, contractDetails, alert.getHigh(), alert.getLow(), alert.getClose());

      alertService.updateState(alert, AlertState.PROCESSED);
    } catch (Exception e) {
      log.error(e.getMessage(), e);
      notificationService.notify(String.format("TradeService.trade(). %s", e.getMessage()));
      alertService.updateStateAndDescription(alert, AlertState.PROCESSED, e.getMessage());
    }
  }

  @Override
  @Transactional
  public void trade(TradeCommandDto tradeCommandDto,
                    StrategyEntity strategy,
                    ContractDetails contractDetails,
                    Position existingPosition) {
    try {
      OrderEntity parentOrderEntity =
          orderService.buildAndSaveParentOrder(tradeCommandDto, strategy, contractDetails,
              existingPosition);
      // outside regular hours IB fills only limit orders, and only those sent with outsideRth
      parentOrderEntity.setOutsideRth(Boolean.TRUE.equals(tradeCommandDto.getOutsideRth())
          && parentOrderEntity.getOrderType() == OrderType.LMT);
      place(parentOrderEntity, strategy, contractDetails, tradeCommandDto.getHigh(), tradeCommandDto.getLow(),
          tradeCommandDto.getClose());

      log.info("Processed trade command: {}", tradeCommandDto);
    } catch (Exception e) {
      log.error(e.getMessage(), e);
      notificationService.notify(String.format("TradeService.trade(). %s", e.getMessage()));
      log.info("Error while processing trade command: {}", tradeCommandDto);
    }
  }

  @Override
  public void buy(TradeCommandDto commandDto) {
  }

  /**
   * Sends an order built from a signal.
   *
   * <p>A market exit first cancels the symbol's working protective orders (an earlier entry's stop and target), so
   * they can't fill after the position is closed and open the opposite position, then goes out on its own. A limit
   * exit may wait a long time for its price, so it goes out with them still working: ProtectionGuard cancels them
   * when the exit fills, or the exit when one of them fills first.
   *
   * <p>An entry's protective orders are planned before anything is sent: if they can't be (bad settings, a stop on
   * the wrong side of the price), the entry is not sent at all, so no position is ever opened without its stop. The
   * entry then goes out held (transmit false), the take profit (if any) held too, and the stop last, which transmits
   * the whole bracket.
   */
  void place(OrderEntity order, StrategyEntity strategy, ContractDetails contractDetails,
             BigDecimal barHigh, BigDecimal barLow, BigDecimal barClose) {
    Contract contract = contractDetails.contract();
    if (!opensPosition(order)) {
      if (order.getOrderType() == OrderType.MKT) {
        int cancelled = orderService.cancelProtectiveOrders(order.getSymbol());
        log.info("Exit for {}: cancelled {} protective order(s) of earlier entries before sending market order {}",
            order.getSymbol(), cancelled, order.getBrokerOrderId());
      } else {
        log.info("Exit for {}: {} order {} at {} goes out with the protective orders still working; they are "
                + "cancelled when it fills", order.getSymbol(), order.getOrderType(), order.getBrokerOrderId(),
            order.getLimitPrice());
      }
      ibClient.placeOrder(contract, createParentOrder(order, contractDetails));
      return;
    }

    List<ProtectiveOrders.Child> protection;
    try {
      protection = ProtectiveOrders.plan(OrderService.protectionSettings(strategy), order.getAction(),
          expectedEntry(order, barHigh, barLow, barClose), order.getTakeProfitPrice(), order.getStopLossPrice());
    } catch (IllegalStateException e) {
      orderService.markNotSent(order, e.getMessage());
      throw new IllegalStateException(String.format("Entry %s %s for %s not sent: %s", order.getAction(),
          order.getSymbol(), strategy.getName(), e.getMessage()), e);
    }
    log.info("Entry {} {} {} {}: expected fill {}, protective orders planned: {}", order.getBrokerOrderId(),
        order.getAction(), order.getQuantity(), order.getSymbol(), expectedEntry(order, barHigh, barLow, barClose),
        protection);
    orderService.applyProtection(order, protection);

    Order parentOrder = createParentOrder(order, contractDetails);
    ibClient.placeOrder(contract, parentOrder);

    Types.Action childAction = parentOrder.action() == Types.Action.BUY ? Types.Action.SELL : Types.Action.BUY;
    for (int i = 0; i < protection.size(); i++) {
      ProtectiveOrders.Child child = protection.get(i);
      OrderEntity childEntity = orderService.buildAndSaveChildOrder(order, child, childAction);
      boolean last = i == protection.size() - 1;
      ibClient.placeOrder(contract, createChildOrder(childEntity, child, parentOrder, last));
    }
    notificationService.notify(entryMessage(order, strategy, protection));
  }

  /** The price the entry is expected to fill at: its limit price, else the signal's close, else the bar's far side. */
  static BigDecimal expectedEntry(OrderEntity order, BigDecimal barHigh, BigDecimal barLow, BigDecimal barClose) {
    if (order.getLimitPrice() != null) {
      return order.getLimitPrice();
    }
    if (barClose != null) {
      return barClose;
    }
    return order.getAction() == Types.Action.BUY ? barHigh : barLow;
  }

  public Order createParentOrder(OrderEntity orderEntity, ContractDetails contractDetails) {
    Order order = baseOrder(orderEntity, contractDetails.contract());
    order.tif(Types.TimeInForce.DAY);
    order.outsideRth(orderEntity.isOutsideRth());
    setLimitOrAuxPrice(order, orderEntity, contractDetails);

    return order;
  }

  /**
   * A protective child as IB needs it. It is GTC, so it keeps protecting a position held overnight (IB cancels the
   * children itself if the DAY entry expires unfilled), and triggers in regular trading hours only. Both children
   * share one OCA group: when one fills, IB cancels the other.
   */
  static Order createChildOrder(OrderEntity orderEntity, ProtectiveOrders.Child child, Order parent, boolean last) {
    Order order = new Order();
    order.orderId(orderEntity.getBrokerOrderId());
    order.action(orderEntity.getAction().name());
    order.orderType(child.type());
    order.totalQuantity(Decimal.get(orderEntity.getQuantity()));
    order.parentId(parent.orderId());
    order.tif(Types.TimeInForce.GTC);
    order.outsideRth(false);
    order.ocaGroup("BRACKET_" + parent.orderId());
    order.ocaType(1);

    if (child.type() == OrderType.LMT) {
      order.lmtPrice(child.limitPrice().doubleValue());
    } else if (child.type() == OrderType.STP) {
      order.auxPrice(child.stopPrice().doubleValue());
    } else if (child.type() == OrderType.TRAIL) {
      // percent of the best price since the entry filled; no start price, so IB starts from the market at the fill
      order.trailingPercent(child.trailingPercent().doubleValue());
    } else {
      throw new IllegalStateException("Unexpected protective order type " + child.type());
    }

    ProtectiveOrders.Adjustment adjustment = child.adjustment();
    if (adjustment != null) {
      order.triggerPrice(adjustment.triggerPrice().doubleValue());
      order.adjustedOrderType(OrderType.TRAIL);
      order.adjustedStopPrice(adjustment.stopPrice().doubleValue());
      order.adjustableTrailingUnit(1); // percent
      order.adjustedTrailingAmount(adjustment.trailingPercent().doubleValue());
    }
    order.transmit(last);
    return order;
  }

  /** "📌 Entry ... · stop ... · take profit ..." for Telegram. */
  static String entryMessage(OrderEntity order, StrategyEntity strategy, List<ProtectiveOrders.Child> protection) {
    ProtectiveOrders.Child stop = protection.get(protection.size() - 1);
    String stopText = switch (stop.type()) {
      case TRAIL -> "trailing " + pct(stop.trailingPercent()) + " (starts near " + plain(stop.initialStop()) + ")";
      default -> stop.adjustment() == null
          ? "fixed " + plain(stop.stopPrice())
          : "fixed " + plain(stop.stopPrice()) + ", trails " + pct(stop.adjustment().trailingPercent()) + " from "
              + plain(stop.adjustment().triggerPrice());
    };
    String takeProfitText = protection.stream()
        .filter(c -> c.role() == ProtectiveOrders.Role.TAKE_PROFIT)
        .findFirst()
        .map(c -> "limit " + plain(c.limitPrice()))
        .orElse(order.getTakeProfitMode() == com.quant.finance.execution.enums.TakeProfitMode.TRAIL_AFTER_TARGET
            ? "tightens the stop at the target"
            : "none (the stop or a signal exits)");
    return String.format("📌 Entry %s %s %s · %s · stop: %s · take profit: %s · order %d", order.getAction(),
        order.getQuantity() == null ? "?" : String.valueOf(order.getQuantity().longValue()), order.getSymbol(),
        strategy.getName(), stopText, takeProfitText, order.getBrokerOrderId());
  }

  private static String pct(BigDecimal percent) {
    return percent.stripTrailingZeros().toPlainString() + "%";
  }

  private static String plain(BigDecimal price) {
    return price == null ? "?" : price.stripTrailingZeros().toPlainString();
  }

  private Order baseOrder(OrderEntity entity, Contract contract) {

    Order order = new Order();
    order.orderId(entity.getBrokerOrderId());
    order.action(entity.getAction().name());
    order.orderType(entity.getOrderType().name());
    order.totalQuantity(Decimal.get(entity.getQuantity()));

    return order;
  }

  private Order setLimitOrAuxPrice(Order order, OrderEntity orderEntity,
                                   ContractDetails contractDetails) {
    setLimitPrice(orderEntity, contractDetails, order);
    order.transmit(!opensPosition(orderEntity));

    return order;
  }

  /** Entry orders are marked with their stop mode (OrderService) and get protective children; exits don't. */
  static boolean opensPosition(OrderEntity orderEntity) {
    return orderEntity.getStopMode() != null;
  }

  @Override
  public void sell(TradeCommandDto commandDto) {
    log.info("StockTradeExecutor.sell()");
  }

  @Override
  public void closeAllPositions(TradeCommandDto commandDto) {

  }
}