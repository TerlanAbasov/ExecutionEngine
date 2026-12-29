package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.ib.client.Types.TimeInForce;
import com.quant.finance.execution.dto.api.ManualOrderRequest;
import com.quant.finance.execution.dto.api.OrderDto;
import com.quant.finance.execution.model.Position;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.generics.TelegramClient;

class TelegramTradeFlowTest {

  private static final Instant NOW = Instant.parse("2026-12-30T15:00:00Z");

  private final TelegramClient telegram = mock(TelegramClient.class);
  private final ManualOrderService manualOrders = mock(ManualOrderService.class);
  private final PositionCloseService closer = mock(PositionCloseService.class);
  private final PositionService positions = mock(PositionService.class);
  private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
  private final TelegramTradeFlow flow = new TelegramTradeFlow(telegram, manualOrders, closer, positions,
      new Clock() {
        @Override
        public java.time.ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return now.get();
        }
      });

  @Test
  void aMarketBuyIsReadFromSymbolAndQuantity() {
    ManualOrderRequest order = TelegramTradeFlow.parseOrder(Action.BUY, "/buy aapl 10".split(" "));

    assertThat(order.symbol()).isEqualTo("AAPL");
    assertThat(order.quantity()).isEqualTo(10d);
    assertThat(order.orderType()).isEqualTo(OrderType.MKT);
    assertThat(order.tif()).isEqualTo(TimeInForce.DAY);
    assertThat(order.stopLossPrice()).isNull();
  }

  @Test
  void aLimitSellWithStopLossTakeProfitAndGtc() {
    ManualOrderRequest order =
        TelegramTradeFlow.parseOrder(Action.SELL, "/sell TSLA 5 lmt 250.5 sl 260 tp 230 gtc".split(" "));

    assertThat(order.side()).isEqualTo(Action.SELL);
    assertThat(order.orderType()).isEqualTo(OrderType.LMT);
    assertThat(order.limitPrice()).isEqualByComparingTo("250.5");
    assertThat(order.stopLossPrice()).isEqualByComparingTo("260");
    assertThat(order.takeProfitPrice()).isEqualByComparingTo("230");
    assertThat(order.tif()).isEqualTo(TimeInForce.GTC);
  }

  @Test
  void badInputSaysWhatIsWrong() {
    assertThatThrownBy(() -> TelegramTradeFlow.parseOrder(Action.BUY, "/buy AAPL".split(" ")))
        .hasMessageContaining("symbol and a quantity");
    assertThatThrownBy(() -> TelegramTradeFlow.parseOrder(Action.BUY, "/buy AAPL 1.5".split(" ")))
        .hasMessageContaining("whole number");
    assertThatThrownBy(() -> TelegramTradeFlow.parseOrder(Action.BUY, "/buy AAPL 10 lmt".split(" ")))
        .hasMessageContaining("needs a price");
    assertThatThrownBy(() -> TelegramTradeFlow.parseOrder(Action.BUY, "/buy AAPL 10 foo".split(" ")))
        .hasMessageContaining("'foo'");
  }

  @Test
  void aBareSellAnswersWithTheUsageInsteadOfNothing() throws Exception {
    assertThat(flow.handleTyped(-100L, "/sell", "telegram:1")).isTrue();

    assertThat(lastSent().getText()).contains("/close SYMBOL").contains("/buy SYMBOL QTY");
    verify(manualOrders, never()).place(any(), anyString());
  }

  @Test
  void theStrategyFormIsLeftToTheCommandParser() {
    assertThat(flow.handleTyped(-100L, "/buy RKLX MACTest BUY 100 MKT 100 DAY", "telegram:1")).isFalse();
    assertThat(flow.handleTyped(-100L, "/positions", "telegram:1")).isFalse();
  }

  @Test
  void aBuyIsPlacedOnlyAfterConfirm() throws Exception {
    when(manualOrders.place(any(), anyString())).thenReturn(order(4242));

    flow.handleTyped(-100L, "/buy AAPL 10 sl 180", "telegram:1");
    SendMessage question = lastSent();
    assertThat(question.getText()).contains("BUY 10 AAPL MKT DAY, stop-loss 180");
    verify(manualOrders, never()).place(any(), anyString());

    flow.onCallback(press(button(question, 0)), "telegram:1");

    ArgumentCaptor<ManualOrderRequest> placed = ArgumentCaptor.forClass(ManualOrderRequest.class);
    verify(manualOrders).place(placed.capture(), eq("telegram:1"));
    assertThat(placed.getValue().stopLossPrice()).isEqualByComparingTo("180");
    assertThat(lastEdit().getText()).contains("Order 4242 saved");

    flow.onCallback(press(button(question, 0)), "telegram:1"); // a second press runs nothing
    verify(manualOrders).place(any(), anyString());
    assertThat(lastEdit().getText()).contains("already answered");
  }

  @Test
  void cancelPlacesNothing() throws Exception {
    flow.handleTyped(-100L, "/buy AAPL 10", "telegram:1");

    flow.onCallback(press(button(lastSent(), 1)), "telegram:1");

    verify(manualOrders, never()).place(any(), anyString());
    assertThat(lastEdit().getText()).contains("Cancelled");
  }

  @Test
  void anExpiredQuestionPlacesNothing() throws Exception {
    flow.handleTyped(-100L, "/buy AAPL 10", "telegram:1");
    now.set(NOW.plus(TelegramTradeFlow.CONFIRM_TTL).plus(Duration.ofSeconds(1)));

    flow.onCallback(press(button(lastSent(), 0)), "telegram:1");

    verify(manualOrders, never()).place(any(), anyString());
    assertThat(lastEdit().getText()).contains("expired");
  }

  @Test
  void closeAsksThenClosesTheWholePosition() throws Exception {
    when(positions.getPositionBySymbol("SNDK")).thenReturn(Position.builder().symbol("SNDK").quantity(115d).build());
    when(closer.close("SNDK", "telegram:1")).thenReturn("Closing SNDK: SELL 115 MKT");

    flow.handleTyped(-100L, "/close sndk", "telegram:1");
    assertThat(lastSent().getText()).contains("Close the whole SNDK position");
    flow.onCallback(press(button(lastSent(), 0)), "telegram:1");

    verify(closer).close("SNDK", "telegram:1");
    assertThat(lastEdit().getText()).contains("Closing SNDK");
  }

  @Test
  void closingWhatIsNotOpenSaysSo() throws Exception {
    flow.handleTyped(-100L, "/close SNDK", "telegram:1");

    assertThat(lastSent().getText()).contains("no open SNDK position");
    verify(closer, never()).close(anyString(), anyString());
  }

  @Test
  void aRefusedOrderIsReported() throws Exception {
    when(manualOrders.place(any(), anyString()))
        .thenThrow(new ManualOrderService.OrderRefusedException("IB is not connected"));

    flow.handleTyped(-100L, "/sell AAPL 10", "telegram:1");
    flow.onCallback(press(button(lastSent(), 0)), "telegram:1");

    assertThat(lastEdit().getText()).contains("Refused: IB is not connected");
  }

  private static OrderDto order(int id) {
    return OrderDto.of(com.quant.finance.execution.entity.OrderEntity.builder().brokerOrderId(id)
        .executions(new java.util.ArrayList<>()).build());
  }

  private static String button(SendMessage message, int index) {
    var markup = (org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup)
        message.getReplyMarkup();
    return markup.getKeyboard().get(0).get(index).getCallbackData();
  }

  private SendMessage lastSent() throws Exception {
    ArgumentCaptor<SendMessage> sent = ArgumentCaptor.forClass(SendMessage.class);
    verify(telegram, atLeastOnce()).execute(sent.capture());
    return sent.getAllValues().stream().filter(SendMessage.class::isInstance).reduce((a, b) -> b).orElseThrow();
  }

  private EditMessageText lastEdit() throws Exception {
    ArgumentCaptor<EditMessageText> edit = ArgumentCaptor.forClass(EditMessageText.class);
    verify(telegram, atLeastOnce()).execute(edit.capture());
    return edit.getAllValues().stream().filter(EditMessageText.class::isInstance).reduce((a, b) -> b).orElseThrow();
  }

  private static CallbackQuery press(String data) {
    Message message = new Message();
    message.setChat(new Chat(-100L, "group"));
    message.setMessageId(9);
    message.setDate((int) NOW.getEpochSecond());
    CallbackQuery callback = new CallbackQuery();
    callback.setId("cb");
    callback.setData(data);
    callback.setMessage(message);
    return callback;
  }
}
