package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.enums.BotCommand;
import com.quant.finance.execution.model.Position;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.chat.Chat;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.generics.TelegramClient;

class TelegramMenuTest {

  private static final Instant NOW = Instant.parse("2026-12-14T12:00:00Z");

  private final TelegramClient telegram = mock(TelegramClient.class);
  private final CommandDispatcher dispatcher = mock(CommandDispatcher.class);
  private final OrderService orders = mock(OrderService.class);
  private final PositionService positions = mock(PositionService.class);
  private final TelegramMenu menu =
      new TelegramMenu(telegram, dispatcher, orders, positions, Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void aCategoryShowsItsButtonsAndABackButton() throws Exception {
    menu.onCallback(press(TelegramMenu.CAT + "ORDERS"), "telegram:1");

    EditMessageText edit = lastEdit();
    assertThat(edit.getText()).contains("Orders");
    assertThat(data(edit.getReplyMarkup())).containsExactly(
        TelegramMenu.RUN + "OPEN_ORDERS", TelegramMenu.PICK + "CANCEL_ORDER",
        TelegramMenu.ASK + "CANCEL_OPEN_ORDERS", TelegramMenu.HOME);
  }

  @Test
  void theMainMenuLeadsToEveryCategoryAndTheEngine() {
    assertThat(data(TelegramMenu.homeButtons())).containsExactly(
        TelegramMenu.CAT + "TRADE", TelegramMenu.CAT + "PORTFOLIO", TelegramMenu.CAT + "ORDERS",
        TelegramMenu.CAT + "ACCOUNT", EngineControlMenu.MENU, TelegramMenu.DAY, LiveStreamsMenu.LIST);
  }

  @Test
  void aReadOnlyCommandRunsAtOnceAndAnswersInAPopup() throws Exception {
    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("📊 Open Positions will be sent", "t1"));

    menu.onCallback(press(TelegramMenu.RUN + "POSITIONS"), "telegram:1");

    assertThat(sentCommand().getCommand()).isEqualTo(BotCommand.POSITIONS);
    ArgumentCaptor<AnswerCallbackQuery> answer = ArgumentCaptor.forClass(AnswerCallbackQuery.class);
    verify(telegram).execute(answer.capture());
    assertThat(answer.getValue().getText()).isEqualTo("📊 Open Positions will be sent");
  }

  @Test
  void aCommandThatChangesSomethingCannotBeRunWithoutAsking() throws Exception {
    menu.onCallback(press(TelegramMenu.RUN + "CLOSE_ALL"), "telegram:1");

    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void closeAllAsksFirstThenRunsOnConfirm() throws Exception {
    menu.onCallback(press(TelegramMenu.ASK + "CLOSE_ALL"), "telegram:1");

    EditMessageText question = lastEdit();
    assertThat(question.getText()).contains("Close all positions?");
    String confirm = data(question.getReplyMarkup()).get(0);
    assertThat(confirm).isEqualTo(TelegramMenu.OK + "CLOSE_ALL:-:" + NOW.getEpochSecond());
    verify(dispatcher, never()).dispatch(any());

    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("📊 closed 2", "t1"));
    menu.onCallback(press(confirm), "telegram:1");

    TradeCommandDto sent = sentCommand();
    assertThat(sent.getCommand()).isEqualTo(BotCommand.CLOSE_ALL);
    assertThat(sent.getIdentifier()).isNull();
    assertThat(sent.getRequestedBy()).isEqualTo("telegram:1");
    assertThat(lastEdit().getText()).isEqualTo("📊 closed 2");
  }

  @Test
  void anOldConfirmationRunsNothing() throws Exception {
    long askedAt = NOW.minus(TelegramMenu.CONFIRM_TTL).minusSeconds(1).getEpochSecond();

    menu.onCallback(press(TelegramMenu.OK + "CANCEL_OPEN_ORDERS:-:" + askedAt), "telegram:1");

    verify(dispatcher, never()).dispatch(any());
    assertThat(lastEdit().getText()).contains("expired");
  }

  @Test
  void cancelAnOrderListsTheOpenOrdersThenCancelsThePickedOne() throws Exception {
    when(orders.findCancellableOrders()).thenReturn(List.of(order(101, "AAPL"), order(102, "MSFT")));

    menu.onCallback(press(TelegramMenu.PICK + "CANCEL_ORDER"), "telegram:1");

    EditMessageText list = lastEdit();
    assertThat(list.getReplyMarkup().getKeyboard()).extracting(row -> row.get(0).getText())
        .containsExactly("#101 BUY 10 AAPL LMT @ 12.5", "#102 BUY 10 MSFT LMT @ 12.5", "⬅ Orders");

    menu.onCallback(press(TelegramMenu.ASK + "CANCEL_ORDER:102"), "telegram:1");
    EditMessageText question = lastEdit();
    assertThat(question.getText()).contains("#102 BUY 10 MSFT LMT @ 12.5");

    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("📊 Order will be cancelled", "t1"));
    menu.onCallback(press(data(question.getReplyMarkup()).get(0)), "telegram:1");

    TradeCommandDto sent = sentCommand();
    assertThat(sent.getCommand()).isEqualTo(BotCommand.CANCEL_ORDER);
    assertThat(sent.getIdentifier()).isEqualTo("102");
  }

  @Test
  void noOpenOrdersSaysSo() throws Exception {
    when(orders.findCancellableOrders()).thenReturn(List.of());

    menu.onCallback(press(TelegramMenu.PICK + "CANCEL_ORDER"), "telegram:1");

    assertThat(lastEdit().getText()).contains("No open orders");
  }

  @Test
  void pnlForOnePositionListsOpenPositionsAndRunsAtOnce() throws Exception {
    when(positions.getAll()).thenReturn(List.of(position("MSFT", 2002, 5.0), position("AAPL", 1001, 100.0),
        position("TSLA", 3003, 0.0)));

    menu.onCallback(press(TelegramMenu.PICK + "PNL_SINGLE"), "telegram:1");

    EditMessageText list = lastEdit();
    assertThat(list.getReplyMarkup().getKeyboard()).extracting(row -> row.get(0).getText())
        .containsExactly("AAPL · 100 · STK", "MSFT · 5 · STK", "⬅ Portfolio");
    String aapl = list.getReplyMarkup().getKeyboard().get(0).get(0).getCallbackData();
    assertThat(aapl).isEqualTo(TelegramMenu.RUN_ID + "PNL_SINGLE:1001");

    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("📊 PnL Single will be sent", "t1"));
    menu.onCallback(press(aapl), "telegram:1");

    TradeCommandDto sent = sentCommand();
    assertThat(sent.getCommand()).isEqualTo(BotCommand.PNL_SINGLE);
    assertThat(sent.getIdentifier()).isEqualTo("1001");
  }

  @Test
  void aClosedPositionIsNotRequested() throws Exception {
    when(positions.getAll()).thenReturn(List.of(position("AAPL", 1001, 0.0)));

    menu.onCallback(press(TelegramMenu.RUN_ID + "PNL_SINGLE:1001"), "telegram:1");
    menu.onCallback(press(TelegramMenu.RUN_ID + "CANCEL_ORDER:1001"), "telegram:1");

    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void aPickOnlyCommandCannotBeAskedOrConfirmed() throws Exception {
    menu.onCallback(press(TelegramMenu.ASK + "PNL_SINGLE:1001"), "telegram:1");
    menu.onCallback(press(TelegramMenu.OK + "PNL_SINGLE:1001:" + NOW.getEpochSecond()), "telegram:1");

    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void startGreetsWithTheMainMenu() throws Exception {
    menu.show(-100L, TelegramMenu.startText());

    ArgumentCaptor<SendMessage> sent = ArgumentCaptor.forClass(SendMessage.class);
    verify(telegram).execute(sent.capture());
    assertThat(sent.getValue().getText()).contains("ExecutionEngine").contains("/menu");
    assertThat(data((InlineKeyboardMarkup) sent.getValue().getReplyMarkup()))
        .isEqualTo(data(TelegramMenu.homeButtons()));
  }

  @Test
  void theTradeSectionOffersBuySellAndClosing() throws Exception {
    menu.onCallback(press(TelegramMenu.CAT + "TRADE"), "telegram:1");

    assertThat(data(lastEdit().getReplyMarkup())).containsExactly(
        TelegramMenu.HELP + "BUY", TelegramMenu.HELP + "SELL", TelegramMenu.PICK + "CLOSE_POSITION",
        TelegramMenu.ASK + "CLOSE_ALL", TelegramMenu.HOME);
  }

  @Test
  void buyShowsHowToTypeATrade() throws Exception {
    menu.onCallback(press(TelegramMenu.HELP + "BUY"), "telegram:1");

    assertThat(lastEdit().getText()).contains("/buy AAPL 10").contains("sl 180 tp 200");
    verify(dispatcher, never()).dispatch(any());
  }

  @Test
  void closeAPositionListsOpenPositionsAsksThenClosesThePickedOne() throws Exception {
    when(positions.getAll()).thenReturn(List.of(position("SNDK", 4004, 115.0), position("TSLA", 3003, 0.0)));

    menu.onCallback(press(TelegramMenu.PICK + "CLOSE_POSITION"), "telegram:1");
    EditMessageText list = lastEdit();
    assertThat(list.getReplyMarkup().getKeyboard()).extracting(row -> row.get(0).getText())
        .containsExactly("SNDK · 115 · STK", "⬅ Trade");
    String sndk = list.getReplyMarkup().getKeyboard().get(0).get(0).getCallbackData();
    assertThat(sndk).isEqualTo(TelegramMenu.ASK + "CLOSE_POSITION:SNDK");

    menu.onCallback(press(sndk), "telegram:1");
    assertThat(lastEdit().getText()).contains("Close a position").contains("SNDK · 115");
    verify(dispatcher, never()).dispatch(any());

    when(dispatcher.dispatch(any())).thenReturn(CommandResult.accepted("🔻 closing SNDK", "t1"));
    menu.onCallback(press(TelegramMenu.OK + "CLOSE_POSITION:SNDK:" + NOW.getEpochSecond()), "telegram:1");

    TradeCommandDto sent = sentCommand();
    assertThat(sent.getCommand()).isEqualTo(BotCommand.CLOSE_POSITION);
    assertThat(sent.getIdentifier()).isEqualTo("SNDK");
    assertThat(lastEdit().getText()).contains("closing SNDK");
  }

  @Test
  void closeAllStillGoesBackToPortfolio() throws Exception {
    menu.onCallback(press(TelegramMenu.ASK + "CLOSE_ALL"), "telegram:1");

    assertThat(data(lastEdit().getReplyMarkup())).contains(TelegramMenu.CAT + "PORTFOLIO");
  }

  @Test
  void unknownButtonsDoNothing() throws Exception {
    menu.onCallback(press(TelegramMenu.RUN + "NOPE"), "telegram:1");
    menu.onCallback(press(TelegramMenu.OK + "BUY:-:" + NOW.getEpochSecond()), "telegram:1");

    verify(dispatcher, never()).dispatch(any());
  }

  private TradeCommandDto sentCommand() {
    ArgumentCaptor<TradeCommandDto> sent = ArgumentCaptor.forClass(TradeCommandDto.class);
    verify(dispatcher, atLeastOnce()).dispatch(sent.capture());
    return sent.getValue();
  }

  private EditMessageText lastEdit() throws Exception {
    ArgumentCaptor<EditMessageText> edit = ArgumentCaptor.forClass(EditMessageText.class);
    verify(telegram, atLeastOnce()).execute(edit.capture());
    return edit.getAllValues().stream()
        .filter(EditMessageText.class::isInstance)
        .reduce((first, second) -> second)
        .orElseThrow();
  }

  private static List<String> data(InlineKeyboardMarkup markup) {
    return markup.getKeyboard().stream().flatMap(row -> row.stream().map(b -> b.getCallbackData())).toList();
  }

  private static Position position(String symbol, int contractId, double quantity) {
    return Position.builder().symbol(symbol).contractId(contractId).securityType("STK").quantity(quantity).build();
  }

  private static OrderEntity order(int brokerOrderId, String symbol) {
    OrderEntity order = new OrderEntity();
    order.setBrokerOrderId(brokerOrderId);
    order.setSymbol(symbol);
    order.setAction(Types.Action.BUY);
    order.setQuantity(10.0);
    order.setOrderType(OrderType.LMT);
    order.setLimitPrice(new BigDecimal("12.50"));
    return order;
  }

  private static CallbackQuery press(String data) {
    Message message = new Message();
    message.setChat(new Chat(-100L, "group"));
    message.setMessageId(7);
    message.setDate((int) NOW.getEpochSecond());
    CallbackQuery callback = new CallbackQuery();
    callback.setId("cb1");
    callback.setData(data);
    callback.setMessage(message);
    return callback;
  }
}
