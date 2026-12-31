package com.quant.finance.execution.service;

import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.enums.BotCommand;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * /control (and /menu's ⚙️ Engine): one message whose buttons deploy, restart, stop or start the engine. Pressing an
 * action turns the message into a question with ✅ Confirm / ❌ Cancel; Confirm runs the same command as /deployengine,
 * /restartengine, ... and shows the answer in place of the buttons. A ✅ answers only for {@link #TTL} after its
 * question was shown (its callback data carries that time). At startup /start and /menu are put first in the bot's
 * command menu, and /control and /streams are added.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EngineControlMenu {

  /** Callback data of this menu's buttons: ec:ask:ACTION, ec:ok:ACTION:EPOCH, ec:menu. */
  static final String PREFIX = "ec:";
  static final String ASK = PREFIX + "ask:";
  static final String OK = PREFIX + "ok:";
  static final String MENU = PREFIX + "menu";
  static final Duration TTL = Duration.ofMinutes(2);
  /** Entries this app adds to the bot's command menu: name -> description. */
  static final Map<String, String> MENU_COMMANDS = menuCommands();

  private final TelegramClient telegramClient;
  private final CommandDispatcher commandDispatcher;
  private final AppParamService params;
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

  private static Map<String, String> menuCommands() {
    Map<String, String> commands = new LinkedHashMap<>();
    commands.put("start", "What this bot does, with the menu");
    commands.put("menu", "All commands as buttons");
    commands.put("day", "Results today so far; after the close, the whole last trading day");
    commands.put("control", "Deploy, restart, stop or start the engine with buttons");
    commands.put("streams", "Live bar streams for DecisionEngine, with restart buttons");
    return commands;
  }

  /** Commands that always head the bot's command menu, in this order. */
  static final List<String> FIRST = List.of("start", "menu");

  /**
   * Puts /start and /menu at the top of the bot's command menu at startup, and adds /control and /streams. The menu may
   * have been set in BotFather, so it is read and only reordered and extended: every command already there stays.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void registerCommand() {
    if (!params.bool(com.quant.finance.execution.config.ExecutionParam.TELEGRAM_ENABLED)) {
      return;
    }
    try {
      // Telegram's BotCommand (a menu entry), not this project's BotCommand enum
      List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> current =
          telegramClient.execute(new GetMyCommands());
      List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> existing =
          current == null ? List.of() : current;
      List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> commands = ordered(existing);
      if (names(commands).equals(names(existing))) {
        return;
      }
      telegramClient.execute(SetMyCommands.builder().commands(commands).build());
      log.info("Telegram: bot command menu set to {}", names(commands));
    } catch (TelegramApiException e) {
      log.warn("Telegram: could not add {} to the command menu: {}", MENU_COMMANDS.keySet(), e.getMessage());
    }
  }

  /** /start and /menu first, then the commands already there in their order, then this app's commands still missing. */
  static List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> ordered(
      List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> existing) {
    List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> out = new ArrayList<>();
    for (String name : FIRST) {
      out.add(existing.stream()
          .filter(c -> name.equals(c.getCommand()))
          .findFirst()
          .orElseGet(() -> new org.telegram.telegrambots.meta.api.objects.commands.BotCommand(
              name, MENU_COMMANDS.get(name))));
    }
    existing.stream().filter(c -> !FIRST.contains(c.getCommand())).forEach(out::add);
    MENU_COMMANDS.forEach((name, description) -> {
      if (out.stream().noneMatch(c -> name.equals(c.getCommand()))) {
        out.add(new org.telegram.telegrambots.meta.api.objects.commands.BotCommand(name, description));
      }
    });
    return out;
  }

  private static List<String> names(List<org.telegram.telegrambots.meta.api.objects.commands.BotCommand> commands) {
    return commands.stream().map(org.telegram.telegrambots.meta.api.objects.commands.BotCommand::getCommand).toList();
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
    } else if (data.startsWith(ASK)) {
      Action.of(data.substring(ASK.length())).ifPresent(action ->
          edit(chatId, messageId, question(action), confirmButtons(action, clock.instant().getEpochSecond())));
    } else if (data.startsWith(OK)) {
      String[] parts = data.substring(OK.length()).split(":");
      Optional<Action> action = parts.length == 2 ? Action.of(parts[0]) : Optional.empty();
      if (action.isEmpty()) {
        return;
      }
      if (expired(parts[1])) {
        edit(chatId, messageId, "⌛ That question has expired. Pick the action again.", backButtons());
        return;
      }
      run(action.get(), chatId, messageId, user);
    }
  }

  private void run(Action action, long chatId, int messageId, String user) {
    TradeCommandDto command = new TradeCommandDto(action.command, chatId, "/control " + action.name());
    command.setRequestedBy(user);
    CommandResult result = commandDispatcher.dispatch(command);
    log.info("AUDIT user={} via=telegram-menu command={} -> {}: {}", user, action.command, result.status(),
        result.message());
    edit(chatId, messageId, action.icon + " " + esc(result.message()), backButtons());
  }

  /** True when the question was asked at {@code epochSecond} more than {@link #TTL} ago (or the time is unreadable). */
  private boolean expired(String epochSecond) {
    try {
      return clock.instant().isAfter(Instant.ofEpochSecond(Long.parseLong(epochSecond)).plus(TTL));
    } catch (NumberFormatException e) {
      return true;
    }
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
        .keyboardRow(new InlineKeyboardRow(TelegramMenu.button("🏠 Main menu", TelegramMenu.HOME)))
        .build();
  }

  static InlineKeyboardMarkup backButtons() {
    return InlineKeyboardMarkup.builder()
        .keyboardRow(new InlineKeyboardRow(TelegramMenu.button("⬅ Engine", MENU),
            TelegramMenu.button("🏠 Main menu", TelegramMenu.HOME)))
        .build();
  }

  static InlineKeyboardMarkup confirmButtons(Action action, long askedAt) {
    return InlineKeyboardMarkup.builder()
        .keyboardRow(new InlineKeyboardRow(
            InlineKeyboardButton.builder().text("✅ Confirm").callbackData(OK + action.name() + ":" + askedAt).build(),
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
