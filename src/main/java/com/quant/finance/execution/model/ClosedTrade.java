package com.quant.finance.execution.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * One round trip of a symbol, from flat to flat, built from the engine's fills.
 *
 * @param longSide           true when it opened with a BUY
 * @param quantity           the shares opened (and closed)
 * @param entryPrice         average price of the opening fills
 * @param exitPrice          average price of the closing fills
 * @param gross              sells minus buys, before commission
 * @param commission         IB's commission on every fill of the trade that it has reported
 * @param net                gross minus commission
 * @param percent            net as a percentage of the entry value (entry price times quantity)
 * @param strategy           the strategy of the opening order, or null
 * @param reason             what closed it: "strategy exit", "stop", "trailing stop", "take-profit", ...
 * @param commissionComplete false while IB hasn't reported the commission of some fill
 * @param lastExecId         IB's id of the closing fill, to report each trade once
 * @param closingOrderId     IB's id of the order whose fill closed it
 */
public record ClosedTrade(String symbol, boolean longSide, double quantity, BigDecimal entryPrice,
                          BigDecimal exitPrice, BigDecimal gross, BigDecimal commission, BigDecimal net,
                          BigDecimal percent, LocalDateTime openedAt, LocalDateTime closedAt, String strategy,
                          String reason, boolean commissionComplete, String lastExecId,
                          Integer closingOrderId) {

  public boolean win() {
    return net.signum() > 0;
  }
}
