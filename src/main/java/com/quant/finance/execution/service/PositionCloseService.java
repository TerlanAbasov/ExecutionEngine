package com.quant.finance.execution.service;

import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.Order;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.ib.client.Types.Action;
import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.model.Position;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

/**
 * Closes open stock positions at market: first cancels the symbol's working orders (so a bracket's take-profit or
 * stop-loss can't fire after the close and open the opposite side), then sends one market order for the whole
 * quantity. Crypto positions are not handled here (they need cash-quantity orders).
 */
@Slf4j
@Service
public class PositionCloseService {

  /** Thrown when a close can't be sent; the message says why. */
  public static class CloseRefusedException extends RuntimeException {
    public CloseRefusedException(String message) {
      super(message);
    }
  }

  private final PositionService positionService;
  private final OrderService orderService;
  private final NotificationService notificationService;
  @Lazy
  @Autowired
  private IBClient ibClient;

  public PositionCloseService(PositionService positionService, OrderService orderService,
                              NotificationService notificationService) {
    this.positionService = positionService;
    this.orderService = orderService;
    this.notificationService = notificationService;
  }

  /** Closes one symbol's position; returns what was sent. */
  public String close(String symbol, String requestedBy) {
    Position position = positionService.getPositionBySymbol(symbol);
    if (position == null || position.getQuantity() == null || position.getQuantity() == 0) {
      throw new CloseRefusedException("No open position in " + symbol);
    }
    if (!"STK".equals(position.getSecurityType())) {
      throw new CloseRefusedException(symbol + " is a " + position.getSecurityType()
          + " position; only stock positions can be closed here");
    }
    if (!ibClient.isConnected()) {
      throw new CloseRefusedException("Not connected to TWS / IB Gateway");
    }

    orderService.cancelOrderBy(symbol);

    Action action = position.getQuantity() > 0 ? Action.SELL : Action.BUY;
    OrderEntity entity = orderService.buildAndSaveCloseOrder(position, action, requestedBy);

    Contract contract = new Contract();
    contract.conid(position.getContractId());
    contract.symbol(position.getSymbol());
    contract.secType(Types.SecType.STK);
    contract.exchange("SMART");
    contract.currency(position.getCurrency());

    Order order = new Order();
    order.orderId(entity.getBrokerOrderId());
    order.action(action);
    order.orderType(OrderType.MKT);
    order.totalQuantity(Decimal.get(entity.getQuantity()));
    order.tif(Types.TimeInForce.DAY);
    order.transmit(true);

    ibClient.placeOrder(contract, order);

    String message = String.format("Closing %s: %s %s at market (order %d), requested by %s",
        symbol, action, Decimal.get(entity.getQuantity()), entity.getBrokerOrderId(), requestedBy);
    log.info(message);
    return message;
  }

  /** Closes every open stock position; returns one line per symbol (sent or why not). */
  public List<String> closeAll(String requestedBy) {
    List<String> results = new ArrayList<>();
    for (Position position : positionService.getAll()) {
      try {
        results.add(close(position.getSymbol(), requestedBy));
      } catch (CloseRefusedException e) {
        results.add("Skipped " + position.getSymbol() + ": " + e.getMessage());
      } catch (Exception e) {
        log.error("Could not close {}", position.getSymbol(), e);
        results.add("Failed " + position.getSymbol() + ": " + e.getMessage());
      }
    }
    if (results.isEmpty()) {
      results.add("No open positions");
    }
    notificationService.notify("Close all positions (" + requestedBy + "):\n" + String.join("\n", results));
    return results;
  }
}
