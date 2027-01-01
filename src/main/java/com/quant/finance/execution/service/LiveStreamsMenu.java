package com.quant.finance.execution.service;

import com.quant.finance.execution.dto.api.MarketSubscriptionsDto;
import com.quant.finance.execution.marketdata.BarSize;
import com.quant.finance.execution.marketdata.LiveBarFeed;
import com.quant.finance.execution.marketdata.MarketHoursService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.ParseMode;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.message.MaybeInaccessibleMessage;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

/**
 * /streams (and /menu's 📡 Live streams): the live bar streams DecisionEngine asked for, with their state, and a
 * 🔄 button for each one that looks stuck (not streaming, or no IB update for {@link #QUIET}). A restart asks ✅ /
 * ❌ first; the ✅ answers for {@link EngineControlMenu#TTL}. Callback data: ls:list, ls:ask:TIMEFRAME:SYMBOL,
 * ls:ok:TIMEFRAME:SYMBOL:EPOCH.
 */
@Slf4j
@Component
public class LiveStreamsMenu {

  static final String PREFIX = "ls:";
  static final String LIST = PREFIX + "list";
  static final String ASK = PREFIX + "ask:";
  static final String OK = PREFIX + "ok:";
  static final Duration QUIET = Duration.ofMinutes(2);
  static final int MAX_LISTED = 40;
  static final int MAX_BUTTONS = 12;

  private final TelegramClient telegramClient;
  private final LiveBarFeed feed;
  private final Clock clock;

  @Autowired
  public LiveStreamsMenu(TelegramClient telegramClient, LiveBarFeed feed) {
    this(telegramClient, feed, Clock.systemUTC());
  }

  LiveStreamsMenu(TelegramClient telegramClient, LiveBarFeed feed, Clock clock) {
    this.telegramClient = telegramClient;
    this.feed = feed;
    this.clock = clock;
  }

  public static boolean isMenuCallback(String data) {
    return data != null && data.startsWith(PREFIX);
  }

  public void show(long chatId) {
    MarketSubscriptionsDto subscriptions = feed.subscriptions();
    try {
      telegramClient.execute(SendMessage.builder()
          .chatId(chatId)
          .text(listText(subscriptions, clock.instant(), feed.isRegularHours(clock.instant())))
          .parseMode(ParseMode.HTML)
          .replyMarkup(listButtons(subscriptions, clock.instant(), feed.isRegularHours(clock.instant())))
          .build());
    } catch (TelegramApiException e) {
      log.error("Telegram: could not send the live streams", e);
    }
  }

  public void onCallback(CallbackQuery callback, String user) {
    String data = callback.getData();
    MaybeInaccessibleMessage message = callback.getMessage();
    answer(callback.getId());
    if (message == null || message.getMessageId() == null) {
      return;
    }
    long chatId = message.getChatId();
    int messageId = message.getMessageId();
    Instant now = clock.instant();
    if (LIST.equals(data)) {
      MarketSubscriptionsDto subscriptions = feed.subscriptions();
      boolean regular = feed.isRegularHours(now);
      edit(chatId, messageId, listText(subscriptions, now, regular), listButtons(subscriptions, now, regular));
    } else if (data.startsWith(ASK)) {
      String[] parts = data.substring(ASK.length()).split(":");
      if (parts.length == 2) {
        edit(chatId, messageId, "🔄 <b>Restart the IB stream of " + esc(parts[1]) + " at " + esc(parts[0])
                + "?</b>\nIt is cancelled and opened again at once; DecisionEngine fills the gap from /bars.",
            confirmButtons(parts[0], parts[1], now.getEpochSecond()));
      }
    } else if (data.startsWith(OK)) {
      String[] parts = data.substring(OK.length()).split(":");
      if (parts.length != 3) {
        return;
      }
      if (expired(parts[2], now)) {
        edit(chatId, messageId, "⌛ That question has expired. Open the list again.", backButtons());
        return;
      }
      edit(chatId, messageId, restart(parts[0], parts[1], user), backButtons());
    }
  }

  String restart(String timeframe, String symbol, String user) {
    try {
      String result = feed.restart(symbol, BarSize.from(timeframe), user);
      log.info("AUDIT user={} via=telegram-menu restart stream {} {} -> {}", user, symbol, timeframe, result);
      return "🔄 " + esc(result);
    } catch (ResponseStatusException e) {
      return "⚠️ " + esc(e.getReason());
    } catch (RuntimeException e) {
      log.warn("Telegram: restart of {} {} failed: {}", symbol, timeframe, e.toString());
      return "⚠️ " + esc(e.getMessage());
    }
  }

  /** Not streaming, never updated, or quiet for a while in regular hours ({@code regular}: IB's calendar). */
  static boolean looksStuck(MarketSubscriptionsDto.Stream stream, Instant now, boolean regular) {
    return !"STREAMING".equals(stream.state())
        || stream.lastUpdateAt() == null
        || (regular && stream.lastUpdateAt().plus(QUIET).isBefore(now));
  }

  static String listText(MarketSubscriptionsDto subscriptions, Instant now) {
    return listText(subscriptions, now, MarketHoursService.weekdayRegularHours(now));
  }

  static String listText(MarketSubscriptionsDto subscriptions, Instant now, boolean regular) {
    List<MarketSubscriptionsDto.Stream> streams = subscriptions.streams();
    long streaming = streams.stream().filter(s -> "STREAMING".equals(s.state())).count();
    long stuck = streams.stream().filter(s -> looksStuck(s, now, regular)).count();
    StringBuilder out = new StringBuilder("📡 <b>Live streams</b>\n")
        .append(streaming).append('/').append(streams.size()).append(" streaming · max ")
        .append(subscriptions.maxStreams()).append(" · ")
        .append(subscriptions.clients() == 0 ? "⚠️ DecisionEngine not connected" : subscriptions.clients() + " client(s)")
        .append('\n');
    if (streams.isEmpty()) {
      return out.append("\nNothing is subscribed: DecisionEngine asks for symbols while it reads IBKR live data.")
          .toString();
    }
    if (stuck > 0) {
      out.append("⚠️ ").append(stuck).append(" need attention (🔄 below)\n");
    }
    out.append('\n');
    streams.stream()
        .sorted((a, b) -> Boolean.compare(looksStuck(b, now, regular), looksStuck(a, now, regular)))
        .limit(MAX_LISTED)
        .forEach(s -> {
          out.append(looksStuck(s, now, regular) ? "🔴 " : "🟢 ").append("<b>").append(esc(s.symbol())).append("</b> ")
              .append(esc(s.timeframe())).append(" · ").append(esc(s.state()));
          if (s.lastUpdateAt() != null) {
            out.append(" · update ").append(ago(s.lastUpdateAt(), now));
          }
          if (s.error() != null) {
            out.append("\n   ").append(esc(s.error()));
          }
          out.append('\n');
        });
    if (streams.size() > MAX_LISTED) {
      out.append("… and ").append(streams.size() - MAX_LISTED).append(" more\n");
    }
    return out.toString();
  }

  static InlineKeyboardMarkup listButtons(MarketSubscriptionsDto subscriptions, Instant now, boolean regular) {
    List<InlineKeyboardRow> rows = new ArrayList<>();
    InlineKeyboardRow row = new InlineKeyboardRow();
    for (MarketSubscriptionsDto.Stream stream : subscriptions.streams().stream()
        .filter(s -> looksStuck(s, now, regular)).limit(MAX_BUTTONS).toList()) {
      row.add(TelegramMenu.button("🔄 " + stream.symbol() + " " + stream.timeframe(),
          ASK + stream.timeframe() + ":" + stream.symbol()));
      if (row.size() == 3) {
        rows.add(row);
        row = new InlineKeyboardRow();
      }
    }
    if (!row.isEmpty()) {
      rows.add(row);
    }
    rows.add(new InlineKeyboardRow(TelegramMenu.button("🔄 Refresh", LIST),
        TelegramMenu.button("🏠 Main menu", TelegramMenu.HOME)));
    return InlineKeyboardMarkup.builder().keyboard(rows).build();
  }

  private static InlineKeyboardMarkup confirmButtons(String timeframe, String symbol, long askedAt) {
    return InlineKeyboardMarkup.builder()
        .keyboardRow(new InlineKeyboardRow(
            InlineKeyboardButton.builder().text("✅ Confirm")
                .callbackData(OK + timeframe + ":" + symbol + ":" + askedAt).build(),
            InlineKeyboardButton.builder().text("❌ Cancel").callbackData(LIST).build()))
        .build();
  }

  private static InlineKeyboardMarkup backButtons() {
    return InlineKeyboardMarkup.builder()
        .keyboardRow(new InlineKeyboardRow(TelegramMenu.button("⬅ Streams", LIST),
            TelegramMenu.button("🏠 Main menu", TelegramMenu.HOME)))
        .build();
  }

  private boolean expired(String epochSecond, Instant now) {
    try {
      return now.isAfter(Instant.ofEpochSecond(Long.parseLong(epochSecond)).plus(EngineControlMenu.TTL));
    } catch (NumberFormatException e) {
      return true;
    }
  }

  static String ago(Instant at, Instant now) {
    long seconds = Math.max(0, Duration.between(at, now).toSeconds());
    if (seconds < 120) {
      return seconds + " s ago";
    }
    if (seconds < 7200) {
      return seconds / 60 + " min ago";
    }
    return seconds / 3600 + " h ago";
  }

  private void edit(long chatId, int messageId, String html, InlineKeyboardMarkup buttons) {
    try {
      telegramClient.execute(EditMessageText.builder()
          .chatId(chatId)
          .messageId(messageId)
          .text(html)
          .parseMode(ParseMode.HTML)
          .replyMarkup(buttons)
          .build());
    } catch (TelegramApiException e) {
      log.error("Telegram: could not update the live streams", e);
    }
  }

  private void answer(String callbackId) {
    try {
      telegramClient.execute(AnswerCallbackQuery.builder().callbackQueryId(callbackId).build());
    } catch (TelegramApiException e) {
      log.debug("Telegram: could not answer callback {}: {}", callbackId, e.getMessage());
    }
  }

  private static String esc(String text) {
    return EngineControlMenu.esc(text);
  }
}
