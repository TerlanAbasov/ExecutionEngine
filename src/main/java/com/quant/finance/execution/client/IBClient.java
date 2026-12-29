package com.quant.finance.execution.client;

import static java.util.concurrent.ThreadLocalRandom.current;

import com.ib.client.Contract;
import com.ib.client.EClientSocket;
import com.ib.client.EJavaSignal;
import com.ib.client.EReader;
import com.ib.client.Order;
import com.ib.client.OrderType;
import com.ib.client.OrderCancel;
import com.ib.client.Util;
import com.ib.controller.AccountSummaryTag;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.service.EWrapperImpl;
import com.quant.finance.execution.service.NotificationService;
import com.quant.finance.execution.service.OrderService;
import com.quant.finance.execution.util.EngineUtil;
import jakarta.annotation.PostConstruct;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class IBClient {
  private static final AtomicInteger orderIds = new AtomicInteger(current()
      .nextInt(1, Integer.MAX_VALUE));

  private static final List<Integer> accountSummaryRequestIds = new CopyOnWriteArrayList<>();

  private static EClientSocket eClientSocket = null;

  private final EWrapperImpl eWrapper;
  private final NotificationService notificationService;
  private final ApplicationProperties properties;
  private static OrderService orderService;

  @Autowired
  public void setOrderRepository(OrderService orderService) {
    IBClient.orderService = orderService;
  }

  @PostConstruct
  public void connect() {
    try {
      EJavaSignal signal = new EJavaSignal();
      eClientSocket = new EClientSocket(eWrapper, signal);

      log.info("Connecting to {}:{}", properties.getClient().getGateway().getHost(),
          properties.getClient().getGateway().getPort());

      eClientSocket.eConnect(properties.getClient().getGateway().getHost(),
          properties.getClient().getGateway().getPort(),
          properties.getClient().getGateway().getId());

      EReader reader = new EReader(eClientSocket, signal);
      reader.start();

      if (isConnected()) {
        log.info("Connected to {}:{}", properties.getClient().getGateway().getHost(),
            properties.getClient().getGateway().getPort());
      }

      new Thread(() -> {
        while (eClientSocket.isConnected()) {
          signal.waitForSignal();
          //log.info("Waiting for signal");
          try {
            reader.processMsgs();
            //log.info("Processing Messages");
          } catch (Exception e) {
            log.error(e.getMessage(), e);
          }
        }
      }).start();

      //todo
      //startAccountUpdates();
    } catch (Exception e) {
      log.error(e.getMessage(), e);
      notificationService.notify(e.getMessage());
    }
  }

  public static void startAPI() {
    if (eClientSocket.isAsyncEConnect()) {
      eClientSocket.startAPI();
    }
  }

  public void disconnect() {
    eClientSocket.eDisconnect();
  }

  public EClientSocket getEClientSocket() {
    return eClientSocket;
  }

  public boolean isConnected() {
    return eClientSocket.isConnected();
  }

  public static synchronized int getNextOrderId() {
    return orderIds.getAndIncrement();
  }

  public static synchronized void setNextOrderId(int ibOrderId) {
    Integer maxDBOrderId = orderService.findMaxBrokerOrderId();
    if (maxDBOrderId != null && maxDBOrderId > ibOrderId) {
      orderIds.set(++maxDBOrderId);
    } else {
      orderIds.set(ibOrderId);
    }
  }

  public void placeOrder(Contract contract, Order order) {
    String message = "";
    try {
      message = String.format(
          "Placing order. Id=%d, parentId=%d, symbol=%s, action=%s, orderType=%s," +
              " quantity=%d, cashQty=%s, limitPrice=%s, auxPrice=%s, tif=%s, transmit=%b",
          order.orderId(), order.parentId(), contract.symbol(), order.action().name(),
          order.getOrderType(), order.totalQuantity().longValue(), order.cashQty(),
          Util.DoubleMaxString(order.lmtPrice()), Util.DoubleMaxString(order.auxPrice()),
          order.tif().name(), order.transmit());

      log.info(message);
      log.info("Order {} sent as: {}", order.orderId(), orderFields(contract, order));
      notificationService.notify(message);
      eClientSocket.placeOrder(order.orderId(), contract, order);
    } catch (Exception e) {
      log.error(e.getMessage(), e);
      notificationService.notify(message + " --> " + e.getMessage());
    }
  }

  /**
   * Every field of an order that this engine may set, so an IB rejection ("Invalid value in field # ...") can be
   * matched with what was sent. Unset prices (Double.MAX_VALUE) are left out.
   */
  static String orderFields(Contract contract, Order order) {
    StringBuilder out = new StringBuilder();
    out.append("conid=").append(contract.conid()).append(" symbol=").append(contract.symbol())
        .append(" secType=").append(contract.getSecType()).append(" exchange=").append(contract.exchange())
        .append(" currency=").append(contract.currency())
        .append(" | action=").append(order.getAction()).append(" type=").append(order.getOrderType())
        .append(" qty=").append(order.totalQuantity()).append(" tif=").append(order.getTif())
        .append(" outsideRth=").append(order.outsideRth()).append(" parentId=").append(order.parentId())
        .append(" transmit=").append(order.transmit())
        .append(" ocaGroup=").append(order.ocaGroup()).append(" ocaType=").append(order.getOcaType())
        .append(" account=").append(order.account());
    appendPrice(out, "lmtPrice", order.lmtPrice());
    appendPrice(out, "auxPrice", order.auxPrice());
    appendPrice(out, "trailingPercent", order.trailingPercent());
    appendPrice(out, "trailStopPrice", order.trailStopPrice());
    appendPrice(out, "triggerPrice", order.triggerPrice());
    if (order.adjustedOrderType() != null && order.adjustedOrderType() != OrderType.None) {
      out.append(" adjustedOrderType=").append(order.adjustedOrderType());
    }
    appendPrice(out, "adjustedStopPrice", order.adjustedStopPrice());
    appendPrice(out, "adjustedTrailingAmount", order.adjustedTrailingAmount());
    if (order.adjustableTrailingUnit() != 0) {
      out.append(" adjustableTrailingUnit=").append(order.adjustableTrailingUnit());
    }
    if (order.cashQty() != Double.MAX_VALUE) {
      out.append(" cashQty=").append(order.cashQty());
    }
    return out.toString();
  }

  private static void appendPrice(StringBuilder out, String name, double value) {
    if (value != Double.MAX_VALUE && !Double.isNaN(value)) {
      out.append(' ').append(name).append('=').append(value);
    }
  }

  public void requestPositions() {
    log.info("Requesting positions");
    eClientSocket.reqPositions();
  }

  public void getContractDetails(int id, Contract contract) {
    log.info("Getting contract details");
    eClientSocket.reqContractDetails(id, contract);
  }

  public void getMarketData(Contract contract) {
    log.info("Requesting market data");
    eClientSocket.reqMarketDataType(1);
    eClientSocket.reqMktData(current().nextInt(), contract, "", false, false,
        null);
  }

  public void cancelOrder(int orderId, OrderCancel orderCancel) {
    log.info("Cancel order with orderId={}", orderId);
    eClientSocket.cancelOrder(orderId, orderCancel);
  }

  private static final AtomicInteger pnlRequestId = new AtomicInteger(0);

  public void requestPnl() {
    pnlRequestId.set(EngineUtil.nextRequestId());
    String accountId = properties.getAccount().getId();

    log.info("Requesting pnl. requestId={}", pnlRequestId.get());
    eClientSocket.reqPnL(pnlRequestId.get(), accountId, "");
  }

  public void cancelPnl() {
    log.info("Cancelling pnl. requestId={}", pnlRequestId.get());
    eClientSocket.cancelPnL(pnlRequestId.get());
  }

  public void requestSinglePnl(int requestId, String accountId, String modelCode, int conId) {
    log.info("Requesting single PNL. requestId={}, accountId={}, modelCode={},conId={}",
        requestId, accountId, modelCode, conId);
    eClientSocket.reqPnLSingle(requestId, accountId, modelCode, conId);
  }

  public void requestSinglePnl(int conId) {
    int requestId = EngineUtil.nextRequestId();
    String accountId = properties.getAccount().getId();

    log.info("Requesting single PNL. requestId={}, accountId={}, conId={}", requestId, accountId,
        conId);

    eClientSocket.reqPnLSingle(requestId, accountId, "", conId);
  }

  public void requestOpenOrders() {
    log.info("Requesting open orders");
    eClientSocket.reqOpenOrders();
  }

  /** Open orders of every client and TWS; each comes back through openOrder, then openOrderEnd. */
  public void requestAllOpenOrders() {
    log.debug("Requesting all open orders");
    eClientSocket.reqAllOpenOrders();
  }

  public void requestAccountUpdates() {
    log.info("Requesting Account Updates");
    eClientSocket.reqAccountUpdates(true, properties.getAccount().getId());
  }

  public void cancelAccountUpdates() {
    log.info("Cancelling Account Updates");
    eClientSocket.reqAccountUpdates(true, properties.getAccount().getId());
  }

  public void requestAccountSummary() {
    log.info("Requesting Account Summary");

    if (!accountSummaryRequestIds.isEmpty()) {
      log.warn("There is existing Account Summary Request");
      return;
    }

    int requestId = EngineUtil.nextRequestId();
    accountSummaryRequestIds.add(requestId);

    eClientSocket.reqAccountSummary(requestId, "All",
        neededAccountSummaryTags());
  }

  public void cancelAccountSummary() {
    log.info("Cancelling Account Summary");

    accountSummaryRequestIds.forEach(eClientSocket::cancelAccountSummary);
    accountSummaryRequestIds.clear();
  }

  private String neededAccountSummaryTags() {
    StringBuilder builder = new StringBuilder();

    //builder.append(AccountSummaryTag.AccountType.name());
    //builder.append(", " + AccountSummaryTag.AvailableFunds.name());
    //builder.append(", " + AccountSummaryTag.NetLiquidation.name());
    //builder.append(", " + AccountSummaryTag.TotalCashValue.name());
    //builder.append(", " + AccountSummaryTag.BuyingPower.name());

    List<String> tagList = neededAccountSummaryTagList();

    for (int i = 0; i < tagList.size(); i++) {
      String tag = tagList.get(i);

      if (i == 0) {
        builder.append(tag);
      } else {
        builder.append("," + tag);
      }
    }

    return builder.toString();
  }

  public static List<String> neededAccountSummaryTagList() {
    return Arrays.asList(
        AccountSummaryTag.AvailableFunds.name(),
        AccountSummaryTag.NetLiquidation.name(),
        AccountSummaryTag.TotalCashValue.name(),
        AccountSummaryTag.BuyingPower.name()
    );
  }
}
