package com.quant.finance.execution.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.quant.finance.execution.dto.api.MarketSubscriptionsDto;
import com.quant.finance.execution.marketdata.BarSize;
import com.quant.finance.execution.marketdata.LiveBarFeed;
import com.quant.finance.execution.marketdata.MarketHoursService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.generics.TelegramClient;

class LiveStreamsMenuTest {

  private static final Instant NOW = Instant.parse("2026-12-07T15:00:30Z"); // a Monday, 10:00 in New York

  private final TelegramClient telegram = mock(TelegramClient.class);
  private final LiveBarFeed feed = mock(LiveBarFeed.class);
  private final LiveStreamsMenu menu = new LiveStreamsMenu(telegram, feed, Clock.fixed(NOW, ZoneOffset.UTC));

  private static MarketSubscriptionsDto subscriptions() {
    return new MarketSubscriptionsDto(50, 1, List.of(
        new MarketSubscriptionsDto.Stream("AAPL", "1Min", "STREAMING", NOW.minusSeconds(5), null, null),
        new MarketSubscriptionsDto.Stream("MSFT", "1Min", "STREAMING", NOW.minusSeconds(600), null, null),
        new MarketSubscriptionsDto.Stream("TSLA", "1Min", "RETRYING", null, null, "no market data permissions")));
  }

  private static List<String> data(InlineKeyboardMarkup markup) {
    return markup.getKeyboard().stream().flatMap(List::stream).map(InlineKeyboardButton::getCallbackData).toList();
  }

  @Test
  void stuckStreamsAreListedFirstAndGetARestartButton() {
    String text = LiveStreamsMenu.listText(subscriptions(), NOW);

    assertThat(text).contains("2/3 streaming", "2 need attention", "no market data permissions");
    assertThat(text.indexOf("TSLA")).isLessThan(text.indexOf("AAPL"));
    assertThat(data(LiveStreamsMenu.listButtons(subscriptions(), NOW, MarketHoursService.weekdayRegularHours(NOW)))).containsExactly(
        LiveStreamsMenu.ASK + "1Min:MSFT", LiveStreamsMenu.ASK + "1Min:TSLA", LiveStreamsMenu.LIST,
        TelegramMenu.HOME);
  }

  @Test
  void aConfirmedRestartRestartsTheStreamAndAnExpiredOneDoesNot() throws Exception {
    when(feed.restart("MSFT", BarSize.MIN1, "telegram:1")).thenReturn("Restarting the IB stream of MSFT at 1Min.");

    menu.onCallback(press(LiveStreamsMenu.OK + "1Min:MSFT:" + NOW.getEpochSecond()), "telegram:1");

    verify(feed).restart("MSFT", BarSize.MIN1, "telegram:1");
    assertThat(lastEdit().getText()).contains("Restarting the IB stream of MSFT");

    menu.onCallback(press(LiveStreamsMenu.OK + "1Min:MSFT:" + NOW.minusSeconds(600).getEpochSecond()), "telegram:1");
    assertThat(lastEdit().getText()).contains("expired");
  }

  @Test
  void springUsesThePublicConstructor() {
    // two constructors: without @Autowired on one, Spring looks for a no-argument constructor and fails at startup
    assertThat(java.util.Arrays.stream(LiveStreamsMenu.class.getConstructors())
        .filter(c -> c.isAnnotationPresent(org.springframework.beans.factory.annotation.Autowired.class)))
        .hasSize(1);
  }

  @Test
  void aRefusedRestartShowsWhy() {
    when(feed.restart("IBM", BarSize.MIN1, "u"))
        .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "IBM is not subscribed at 1Min"));

    assertThat(menu.restart("1Min", "IBM", "u")).contains("IBM is not subscribed");
  }

  private EditMessageText lastEdit() throws Exception {
    ArgumentCaptor<EditMessageText> edit = ArgumentCaptor.forClass(EditMessageText.class);
    verify(telegram, org.mockito.Mockito.atLeastOnce()).execute(edit.capture());
    return edit.getValue();
  }

  private static CallbackQuery press(String data) {
    Message message = new Message();
    message.setMessageId(7);
    message.setChat(new org.telegram.telegrambots.meta.api.objects.chat.Chat(1L, "private"));
    CallbackQuery callback = new CallbackQuery();
    callback.setId("cb");
    callback.setData(data);
    callback.setMessage(message);
    return callback;
  }
}
