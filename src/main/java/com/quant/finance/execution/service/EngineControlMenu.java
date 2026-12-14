package com.quant.finance.execution.service;

import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.enums.BotCommand;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.ParseMode;
import org.telegram.telegrambots.meta.api.methods.commands.GetMyCommands;
import org.telegram.telegrambots.meta.api.methods.commands.SetMyCommands;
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
 * /control: one message whose buttons deploy, restart, stop or start the engine. Pressing an action turns the message
 * into a question with ✅ Confirm / ❌ Cancel; Confirm runs the same command as /deployengine, /restartengine, ... and
 * shows the answer in place of the buttons. A menu older than {@link #TTL} no longer runs anything.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EngineControlMenu {

  /** Callback data of this menu's buttons: ec:ask:ACTION, ec:ok:ACTION, ec:menu. */
  static final String PREFIX = "ec:";
  static final String ASK = PREFIX + "ask:";
  static final String OK = PREFIX + "ok:";
  static final String MENU = PREFIX + "menu";
  static final Duration TTL = Duration.ofMinutes(10);
  static final String COMMAND = "control";
  static final String COMMAND_DESCRIPTION = "Deploy, restart, stop or start the engine with buttons";

  private final TelegramClient telegramClient;
  private final CommandDispatcher commandDispatcher;
  private final ApplicationProperties properties;
  private final Clock clock = Clock.systemUTC();

  enum Action {
    DEPLOY("🚀", "Deploy main", BotCommand.DEPLOY_ENGINE,
        "Pull main, build, and restart the engine if anything changed. Order management pauses for about a minute"
            + " during the restart. A failed build keeps the running version and is reported here."),
    RESTART("🔄", "Restart", BotCommand.RESTART_ENGINE,
        "Live order management pauses until the engine is back, usually under a minute."),
    STOP("⏹", "Stop", BotCommand.STOP_ENGINE,
        "No orders are managed until the engine is started again (from EngineUI or on the server: this bot stops"
            + " with it)."),
    START("▶", "Start", BotCommand.START_ENGINE,
        "Starts the engine service. Nothing happens if it is already running.");

    final String icon;
    final String label;
    final BotCommand command;
    final String warning;

    Action(String icon, String label, BotCommand command, String warning) {
      this.icon = icon;
      this.label = label;
      this.command = command;
      this.warning = warning;
    }

    static Optional<Action> of(String name) {
      return Arrays.stream(values()).filter(a -> a.name().equals(name)).findFirst();
    }
  }

  /**
   * Puts /control into the bot's command menu at startup. The menu may have been set in BotFather, so it is read and
   * only extended: every command already there stays.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void registerCommand() {
    if (!properties.getClient().getTelegram().isEnabled()) {
      return;
    }
    try {
      // Telegram's BotCommand (a menu entry), not this project's BotCommand enum
      List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> current =
          telegramClient.execute(new GetMyCommands());
      List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> commands =
          new ArrayList<>(current == null ? List.of() : current);
      if (commands.stream().anyMatch(c -> COMMAND.equals(c.getCommand()))) {
        return;
      }
      commands.add(new org.telegram.telegrambots.meta.api.objects.commands.BotCommand(COMMAND, COMMAND_DESCRIPTION));
      telegramClient.execute(SetMyCommands.builder().commands(commands).build());
      log.info("Telegram: added /{} to the bot's command menu ({} commands)", COMMAND, commands.size());
    } catch (TelegramApiException e) {
      log.warn("Telegram: could not add /{} to the command menu: {}", COMMAND, e.getMessage());
    }
  }

  public static boolean isMenuCallback(String data) {
    return data != null && data.startsWith(PREFIX);
  }

  /** Sends the menu to {@code chatId}. */
  public void show(long chatId) {
    execute(SendMessage.builder()
        .chatId(chatId)
        .text(menuText())
        .parseMode(ParseMode.HTML)
        .replyMarkup(menuButtons())
        .build());
  }

  /** Handles a press of one of this menu's buttons by {@code user} (for the audit log). */
  public void onCallback(CallbackQuery callback, String user) {
    String data = callback.getData();
    MaybeInaccessibleMessage message = callback.getMessage();
    answer(callback.getId());
    if (message == null || message.getMessageId() == null) {
      return;
    }
    long chatId = message.getChatId();
    int messageId = message.getMessageId();

    if (MENU.equals(data)) {
      edit(chatId, messageId, menuText(), menuButtons());
      return;
    }
    if (expired(message)) {
      edit(chatId, messageId, "⌛ This menu has expired. Send /control again.", null);
      return;
    }
    if (data.startsWith(ASK)) {
      Action.of(data.substring(ASK.length())).ifPresent(action ->
          edit(chatId, messageId, question(action), confirmButtons(action)));
    } else if (data.startsWith(OK)) {
      Action.of(data.substring(OK.length())).ifPresent(action -> run(action, chatId, messageId, user));
    }
  }

  private void run(Action action, long chatId, int messageId, String user) {
    TradeCommandDto command = new TradeCommandDto(action.command, chatId, "/control " + action.name());
    command.setRequestedBy(user);
    CommandResult result = commandDispatcher.dispatch(command);
    log.info("AUDIT user={} via=telegram-menu command={} -> {}: {}", user, action.command, result.status(),
        result.message());
    edit(chatId, messageId, action.icon + " " + esc(result.message()), null);
  }

  private boolean expired(MaybeInaccessibleMessage message) {
    Integer sent = message.getDate();
    return sent == null || sent == 0
        || clock.instant().isAfter(Instant.ofEpochSecond(sent).plus(TTL));
  }

  static String menuText() {
    return "⚙️ <b>ExecutionEngine</b>\nWhat should it do?";
  }

  static String question(Action action) {
    return action.icon + " <b>" + action.label + " ExecutionEngine?</b>\n" + esc(action.warning);
  }

  static InlineKeyboardMarkup menuButtons() {
    return InlineKeyboardMarkup.builder()
        .keyboardRow(new InlineKeyboardRow(button(Action.DEPLOY, ASK), button(Action.RESTART, ASK)))
        .keyboardRow(new InlineKeyboardRow(button(Action.STOP, ASK), button(Action.START, ASK)))
        .build();
  }

  static InlineKeyboardMarkup confirmButtons(Action action) {
    return InlineKeyboardMarkup.builder()
        .keyboardRow(new InlineKeyboardRow(
            InlineKeyboardButton.builder().text("✅ Confirm").callbackData(OK + action.name()).build(),
            InlineKeyboardButton.builder().text("❌ Cancel").callbackData(MENU).build()))
        .build();
  }

  private static InlineKeyboardButton button(Action action, String prefix) {
    return InlineKeyboardButton.builder()
        .text(action.icon + " " + action.label)
        .callbackData(prefix + action.name())
        .build();
  }

  private void edit(long chatId, int messageId, String html, InlineKeyboardMarkup buttons) {
    execute(EditMessageText.builder()
        .chatId(chatId)
        .messageId(messageId)
        .text(html)
        .parseMode(ParseMode.HTML)
        .replyMarkup(buttons)
        .build());
  }

  private void answer(String callbackId) {
    try {
      telegramClient.execute(AnswerCallbackQuery.builder().callbackQueryId(callbackId).build());
    } catch (TelegramApiException e) {
      log.debug("Telegram: could not answer callback {}: {}", callbackId, e.getMessage());
    }
  }

  private void execute(SendMessage message) {
    try {
      telegramClient.execute(message);
    } catch (TelegramApiException e) {
      log.error("Telegram: could not send the engine menu", e);
    }
  }

  private void execute(EditMessageText edit) {
    try {
      telegramClient.execute(edit);
    } catch (TelegramApiException e) {
      log.error("Telegram: could not update the engine menu", e);
    }
  }

  static String esc(String text) {
    return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }
}
