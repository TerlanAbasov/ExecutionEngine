package com.quant.finance.execution.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.ib.client.Contract;
import com.ib.client.Decimal;
import com.ib.client.Order;
import com.ib.client.OrderType;
import com.ib.client.Types;
import org.junit.jupiter.api.Test;

class IBClientOrderFieldsTest {

  @Test
  void aProtectiveStopIsLoggedWithEveryFieldThatWasSetAndNoUnsetPrices() {
    Contract contract = new Contract();
    contract.symbol("SNDK");
    contract.secType(Types.SecType.STK);
    Order order = new Order();
    order.orderId(1011363563);
    order.action(Types.Action.SELL);
    order.orderType(OrderType.STP);
    order.totalQuantity(Decimal.get(115));
    order.auxPrice(77.37);
    order.parentId(1011363561);
    order.tif(Types.TimeInForce.GTC);
    order.ocaGroup("BRACKET_1011363561");
    order.ocaType(1);
    order.transmit(true);

    String fields = IBClient.orderFields(contract, order);

    assertThat(fields).contains("symbol=SNDK", "action=SELL", "type=STP", "qty=115", "tif=GTC", "parentId=1011363561",
        "ocaGroup=BRACKET_1011363561", "ocaType=1", "auxPrice=77.37", "outsideRth=false");
    assertThat(fields).doesNotContain("lmtPrice", "triggerPrice", "adjustedOrderType", "cashQty");
  }
}
