package com.quant.finance.execution.service;

import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.command.CommandParser;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.security.UserLoggingFilter;
import org.slf4j.MDC;
import com.quant.finance.execution.enums.BotCommand;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.longpolling.starter.SpringLongPollingBot;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.generics.TelegramClient;

@Service
@Profile("prod")
@RequiredArgsConstructor
@Slf4j
public class TelegramBotHandler
    implements SpringLongPollingBot, LongPollingSingleThreadUpdateConsumer {
  private final ApplicationProperties properties;
  private final AppParamService params;
  private final CommandParser commandParser;
  private final CommandDispatcher commandDispatcher;
  private final TelegramClient telegramClient;
  private final EngineControlMenu engineControlMenu;
  private final TelegramMenu telegramMenu;
  private final LiveStreamsMenu liveStreamsMenu;
  private final TelegramTradeFlow telegramTradeFlow;
  private final NotificationService notificationService;

  @PostConstruct
  public void init() {
    log.info("TelegramBotHandler initialized!");

    //Update update = new Update();
    //Message message = new Message();
    //
    //message.setText("/buy RKLX MACTest BUY 100 MKT 100 DAY");
    //update.setMessage(message);
  }

  @Override
  public String getBotToken() {
    return properties.getClient().getTelegram().getToken();
  }

  @Override
  public LongPollingSingleThreadUpdateConsumer getUpdatesConsumer() {
    return this;
  }

  @Override
  public void consume(Update update) {
    if (update.hasCallbackQuery()) {
      onCallback(update.getCallbackQuery());
      return;
    }
    if (!update.hasMessage() || !update.getMessage().hasText()) {
      return;
    }

    Long chatId = update.getMessage().getChatId();
    String text = update.getMessage().getText();
    log.info("\uD83D\uDCE9 '{}' command text received from chatId={}", text, chatId);

    String allowedChatId = params.string(com.quant.finance.execution.config.ExecutionParam.TELEGRAM_CHAT_ID);
    if (allowedChatId == null || !allowedChatId.equals(String.valueOf(chatId))) {
      log.warn("AUDIT user=telegram:{} refused: not the configured chat. text='{}'", chatId, text);
      return;
    }

    String user = "telegram:" + chatId;
    try (MDC.MDCCloseable ignored = MDC.putCloseable(UserLoggingFilter.MDC_KEY, user)) {
      if (isCommand(text, "/control")) {
        log.info("AUDIT user={} /control menu", user);
        engineControlMenu.show(chatId);
        return;
      }
      if (isCommand(text, "/start")) {
        log.info("AUDIT user={} /start", user);
        telegramMenu.show(chatId, TelegramMenu.startText());
        return;
      }
      if (isCommand(text, "/streams")) {
        log.info("AUDIT user={} /streams", user);
        liveStreamsMenu.show(chatId);
        return;
      }
      if (isCommand(text, "/day")) {
        log.info("AUDIT user={} /day", user);
        telegramMenu.show(chatId, telegramMenu.daySummary());
        return;
      }
      if (isCommand(text, "/menu")) {
        log.info("AUDIT user={} /menu", user);
        telegramMenu.show(chatId);
        return;
      }
      if (isCommand(text, "/help") || isCommand(text, "/trade")) {
        log.info("AUDIT user={} {}", user, text.trim());
        telegramMenu.show(chatId, helpText());
        return;
      }
      if (telegramTradeFlow.handleTyped(chatId, text, user)) {
        return;
      }
      TradeCommandDto cmd = commandParser.parse(text, chatId);
      cmd.setRequestedBy(user);

      if (cmd.getCommand() != BotCommand.UNKNOWN) {
        CommandResult result = commandDispatcher.dispatch(cmd);
        log.info("AUDIT user={} command={} -> {}: {}", user, cmd.getCommand(), result.status(), result.message());
        notificationService.notify(result.message()); // a typed command gets its answer, like a button's popup
      } else {
        log.warn("AUDIT user={} unknown command '{}'", user, text);
        telegramMenu.show(chatId, "🤔 I don't know <code>" + TelegramMenu.esc(text.trim().split("\\s+")[0])
            + "</code>.\n\n" + helpText());
      }
    }
  }

  /** What the bot understands, for /help and unknown commands. */
  static String helpText() {
    return "<b>Commands</b>\n"
        + "/menu all actions as buttons (💹 Trade opens and closes positions)\n"
        + "/day today's results so far (after the close: the whole last trading day)\n"
        + "/positions · /pnl · /openorders · /streams · /control\n\n"
        + TelegramTradeFlow.USAGE;
  }

  /** {@code command} or {@code command@ThisBot}. */
  private static boolean isCommand(String text, String command) {
    String head = text.trim().split("\\s+")[0].toLowerCase();
    return head.equals(command) || head.startsWith(command + "@");
  }

  /** A press of an inline button: only from the configured chat, like typed commands. */
  private void onCallback(CallbackQuery callback) {
    String data = callback.getData();
    boolean engineMenu = EngineControlMenu.isMenuCallback(data);
    boolean streamsMenu = LiveStreamsMenu.isMenuCallback(data);
    boolean trade = TelegramTradeFlow.isCallback(data);
    if (!engineMenu && !streamsMenu && !trade && !TelegramMenu.isMenuCallback(data) || callback.getMessage() == null) {
      return;
    }
    Long chatId = callback.getMessage().getChatId();
    String allowedChatId = params.string(com.quant.finance.execution.config.ExecutionParam.TELEGRAM_CHAT_ID);
    String user = "telegram:" + (callback.getFrom() == null ? chatId : callback.getFrom().getId());
    if (allowedChatId == null || !allowedChatId.equals(String.valueOf(chatId))) {
      log.warn("AUDIT user={} refused: button pressed outside the configured chat {}", user, chatId);
      return;
    }
    try (MDC.MDCCloseable ignored = MDC.putCloseable(UserLoggingFilter.MDC_KEY, user)) {
      log.info("AUDIT user={} pressed {}", user, callback.getData());
      if (trade) {
        telegramTradeFlow.onCallback(callback, user);
      } else if (engineMenu) {
        engineControlMenu.onCallback(callback, user);
      } else if (streamsMenu) {
        liveStreamsMenu.onCallback(callback, user);
      } else {
        telegramMenu.onCallback(callback, user);
      }
    }
  }
}
