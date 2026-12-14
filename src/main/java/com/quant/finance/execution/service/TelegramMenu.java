package com.quant.finance.execution.service;

import com.quant.finance.execution.command.CommandDispatcher;
import com.quant.finance.execution.dto.CommandResult;
import com.quant.finance.execution.dto.TradeCommandDto;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.enums.BotCommand;
import com.quant.finance.execution.model.Position;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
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
 * /menu: every command as buttons, in one message that changes in place. Read-only commands run at once (their answer
 * arrives as the usual notification, and a short popup confirms the tap); commands that change something ask ✅ / ❌
 * first; "Cancel an order" lists the open orders to pick from, "PnL for one position" the open positions. The ⚙️
 * Engine screen is {@link EngineControlMenu}.
 * Trades (/buy, /sell) stay typed.
 *
 * <p>Callback data, all under {@value #PREFIX}: {@code home}, {@code cat:CATEGORY}, {@code run:COMMAND},
 * {@code ask:COMMAND[:ID]}, {@code ok:COMMAND:ID:EPOCH}, {@code pick:COMMAND} and {@code runid:COMMAND:ID}. A ✅ answers only for
 * {@link #CONFIRM_TTL} after its question was shown.
 */
@Slf4j
@Component
public class TelegramMenu {

  static final String PREFIX = "mn:";
  static final String HOME = PREFIX + "home";
  static final String CAT = PREFIX + "cat:";
  static final String RUN = PREFIX + "run:";
  static final String ASK = PREFIX + "ask:";
  static final String OK = PREFIX + "ok:";
  static final String PICK = PREFIX + "pick:";
  static final String RUN_ID = PREFIX + "runid:";
  static final Duration CONFIRM_TTL = Duration.ofMinutes(2);
  static final int MAX_PICK = 20;
  private static final String NONE = "-";

  /** A button that runs a command: at once, after ✅, or after picking an order. */
  enum Item {
    POSITIONS("📊 Positions", BotCommand.POSITIONS, Mode.RUN, null),
    SYNC_POSITIONS("🔁 Sync positions", BotCommand.SYNC_POSITIONS, Mode.RUN, null),
    PNL("💰 PnL", BotCommand.PNL, Mode.RUN, null),
    CANCEL_PNL("🔕 Stop PnL", BotCommand.CANCEL_PNL, Mode.RUN, null),
    PNL_SINGLE("📍 PnL for one position", BotCommand.PNL_SINGLE, Mode.PICK_RUN, null),
    CLOSE_ALL("⚠️ Close all positions", BotCommand.CLOSE_ALL, Mode.ASK,
        "Sends a closing order for every open position."),
    OPEN_ORDERS("📋 Open orders", BotCommand.OPEN_ORDERS, Mode.RUN, null),
    CANCEL_ORDER("✖️ Cancel an order", BotCommand.CANCEL_ORDER, Mode.PICK,
        "Cancels this order at the broker."),
    CANCEL_OPEN_ORDERS("⚠️ Cancel all open orders", BotCommand.CANCEL_OPEN_ORDERS, Mode.ASK,
        "Cancels every working order at the broker."),
    START_ACCOUNT_SUMMARY("▶ Account summary", BotCommand.START_ACCOUNT_SUMMARY, Mode.RUN, null),
    STOP_ACCOUNT_SUMMARY("⏹ Stop account summary", BotCommand.STOP_ACCOUNT_SUMMARY, Mode.RUN, null),
    START_ACCOUNT_UPDATES("▶ Account updates", BotCommand.START_ACCOUNT_UPDATES, Mode.RUN, null),
    STOP_ACCOUNT_UPDATES("⏹ Stop account updates", BotCommand.STOP_ACCOUNT_UPDATES, Mode.RUN, null);

    final String label;
    final BotCommand command;
    final Mode mode;
    final String warning;

    Item(String label, BotCommand command, Mode mode, String warning) {
      this.label = label;
      this.command = command;
      this.mode = mode;
      this.warning = warning;
    }

    static Optional<Item> of(String name) {
      return Arrays.stream(values()).filter(i -> i.name().equals(name)).findFirst();
    }
  }

  /** RUN: at once. ASK: after ✅. PICK: pick an item, then ✅. PICK_RUN: pick an item, then at once (read-only). */
  enum Mode { RUN, ASK, PICK, PICK_RUN;

    boolean asks() {
      return this == ASK || this == PICK;
    }
  }

  enum Category {
    PORTFOLIO("📊 Portfolio", "Positions and PnL.",
        List.of(Item.POSITIONS, Item.SYNC_POSITIONS, Item.PNL, Item.CANCEL_PNL, Item.PNL_SINGLE, Item.CLOSE_ALL)),
    ORDERS("📋 Orders", "Working orders.",
        List.of(Item.OPEN_ORDERS, Item.CANCEL_ORDER, Item.CANCEL_OPEN_ORDERS)),
    ACCOUNT("👤 Account", "Account summary and account updates from the broker.",
        List.of(Item.START_ACCOUNT_SUMMARY, Item.STOP_ACCOUNT_SUMMARY, Item.START_ACCOUNT_UPDATES,
            Item.STOP_ACCOUNT_UPDATES));

    final String label;
    final String about;
    final List<Item> items;

    Category(String label, String about, List<Item> items) {
      this.label = label;
      this.about = about;
      this.items = items;
    }

    static Optional<Category> of(String name) {
      return Arrays.stream(values()).filter(c -> c.name().equals(name)).findFirst();
    }

    static Category containing(Item item) {
      return Arrays.stream(values()).filter(c -> c.items.contains(item)).findFirst().orElse(PORTFOLIO);
    }
  }

  private final TelegramClient telegramClient;
  private final CommandDispatcher commandDispatcher;
  private final OrderService orderService;
  private final PositionService positionService;
  private final Clock clock;

  @Autowired
  public TelegramMenu(TelegramClient telegramClient, CommandDispatcher commandDispatcher, OrderService orderService,
                      PositionService positionService) {
    this(telegramClient, commandDispatcher, orderService, positionService, Clock.systemUTC());
  }

  TelegramMenu(TelegramClient telegramClient, CommandDispatcher commandDispatcher, OrderService orderService,
               PositionService positionService, Clock clock) {
    this.telegramClient = telegramClient;
    this.commandDispatcher = commandDispatcher;
    this.orderService = orderService;
    this.positionService = positionService;
    this.clock = clock;
  }

  public static boolean isMenuCallback(String data) {
    return data != null && data.startsWith(PREFIX);
  }

  /** Sends the main menu to {@code chatId}. */
  public void show(long chatId) {
    show(chatId, homeText());
  }

  /** Sends {@code html} with the main menu's buttons: /start uses it with a greeting. */
  public void show(long chatId, String html) {
    try {
      telegramClient.execute(SendMessage.builder()
          .chatId(chatId)
          .text(html)
          .parseMode(ParseMode.HTML)
          .replyMarkup(homeButtons())
          .build());
    } catch (TelegramApiException e) {
      log.error("Telegram: could not send the menu", e);
    }
  }

  /** Handles a press of one of the menu's buttons by {@code user} (for the audit log). */
  public void onCallback(CallbackQuery callback, String user) {
    String data = callback.getData();
    MaybeInaccessibleMessage message = callback.getMessage();
    if (message == null || message.getMessageId() == null) {
      answer(callback.getId(), null);
      return;
    }
    Screen screen = new Screen(message.getChatId(), message.getMessageId());
    String popup = null;
    if (HOME.equals(data)) {
      screen.show(homeText(), homeButtons());
    } else if (data.startsWith(CAT)) {
      Category.of(data.substring(CAT.length())).ifPresent(c -> screen.show(categoryText(c), categoryButtons(c)));
    } else if (data.startsWith(RUN)) {
      popup = Item.of(data.substring(RUN.length()))
          .filter(i -> i.mode == Mode.RUN)
          .map(i -> dispatch(i, null, screen.chatId, user).message())
          .orElse(null);
    } else if (data.startsWith(ASK)) {
      ask(data.substring(ASK.length()), screen);
    } else if (data.startsWith(OK)) {
      confirm(data.substring(OK.length()), screen, user);
    } else if (data.startsWith(PICK)) {
      Item.of(data.substring(PICK.length())).ifPresent(i -> {
        if (i == Item.CANCEL_ORDER) {
          pickOrder(screen);
        } else if (i == Item.PNL_SINGLE) {
          pickPosition(screen);
        }
      });
    } else if (data.startsWith(RUN_ID)) {
      popup = runPicked(data.substring(RUN_ID.length()), screen.chatId, user);
    }
    answer(callback.getId(), popup);
  }

  /** {@code ask:ITEM} or {@code ask:ITEM:ID}: the question, with ✅ carrying the time it was asked. */
  private void ask(String rest, Screen screen) {
    String[] parts = rest.split(":", 2);
    Optional<Item> item = Item.of(parts[0]).filter(i -> i.mode.asks());
    if (item.isEmpty()) {
      return;
    }
    String id = parts.length > 1 ? parts[1] : NONE;
    Item it = item.get();
    String subject = it == Item.CANCEL_ORDER ? describeOrder(id) : null;
    String text = "❓ <b>" + esc(plain(it.label)) + (subject == null ? "" : ": " + esc(subject)) + "?</b>\n"
        + esc(it.warning);
    String back = it.mode == Mode.PICK ? PICK + it.name() : CAT + Category.containing(it).name();
    screen.show(text, rows(List.of(
        button("✅ Confirm", OK + it.name() + ":" + id + ":" + clock.instant().getEpochSecond()),
        button("❌ Cancel", back))));
  }

  /** {@code ok:ITEM:ID:EPOCH}: runs the command when the question is recent enough. */
  private void confirm(String rest, Screen screen, String user) {
    String[] parts = rest.split(":");
    if (parts.length != 3) {
      return;
    }
    Optional<Item> item = Item.of(parts[0]).filter(i -> i.mode.asks());
    if (item.isEmpty()) {
      return;
    }
    Category home = Category.containing(item.get());
    long askedAt;
    try {
      askedAt = Long.parseLong(parts[2]);
    } catch (NumberFormatException e) {
      return;
    }
    if (clock.instant().getEpochSecond() - askedAt > CONFIRM_TTL.toSeconds()) {
      screen.show("⌛ That question has expired. Pick the action again.", rows(List.of(back(home))));
      return;
    }
    String id = NONE.equals(parts[1]) ? null : parts[1];
    CommandResult result = dispatch(item.get(), id, screen.chatId, user);
    screen.show(esc(result.message()), rows(List.of(back(home), button("🏠 Main menu", HOME))));
  }

  private void pickOrder(Screen screen) {
    List<OrderEntity> orders = orderService.findCancellableOrders();
    List<List<InlineKeyboardButton>> rows = new ArrayList<>();
    orders.stream().limit(MAX_PICK).forEach(o ->
        rows.add(List.of(button(describe(o), ASK + Item.CANCEL_ORDER.name() + ":" + o.getBrokerOrderId()))));
    rows.add(List.of(back(Category.ORDERS)));
    String text = orders.isEmpty()
        ? "📋 No open orders to cancel."
        : "✖️ <b>Cancel which order?</b>" + (orders.size() > MAX_PICK
            ? "\nShowing " + MAX_PICK + " of " + orders.size() + "." : "");
    screen.show(text, markup(rows));
  }

  /** {@code PNL_SINGLE:CONID}: requests that position's PnL when it is still open; the popup says what happened. */
  private String runPicked(String rest, long chatId, String user) {
    String[] parts = rest.split(":");
    if (parts.length != 2 || Item.of(parts[0]).filter(i -> i == Item.PNL_SINGLE).isEmpty()) {
      return null;
    }
    Optional<Position> position = openPositions().stream()
        .filter(p -> String.valueOf(p.getContractId()).equals(parts[1]))
        .findFirst();
    if (position.isEmpty()) {
      return "That position is no longer open.";
    }
    return dispatch(Item.PNL_SINGLE, parts[1], chatId, user).message();
  }

  private void pickPosition(Screen screen) {
    List<Position> positions = openPositions();
    List<List<InlineKeyboardButton>> rows = new ArrayList<>();
    positions.stream().limit(MAX_PICK).forEach(p ->
        rows.add(List.of(button(describe(p), RUN_ID + Item.PNL_SINGLE.name() + ":" + p.getContractId()))));
    rows.add(List.of(back(Category.PORTFOLIO)));
    String text = positions.isEmpty()
        ? "📍 No open positions."
        : "📍 <b>PnL for which position?</b>\nThe PnL is sent as a message." + (positions.size() > MAX_PICK
            ? "\nShowing " + MAX_PICK + " of " + positions.size() + "." : "");
    screen.show(text, markup(rows));
  }

  /** Positions with a quantity and a contract id, by symbol. */
  private List<Position> openPositions() {
    return positionService.getAll().stream()
        .filter(p -> p.getContractId() != null && p.getQuantity() != null && p.getQuantity() != 0)
        .sorted(java.util.Comparator.comparing(p -> String.valueOf(p.getSymbol())))
        .toList();
  }

  static String describe(Position p) {
    return p.getSymbol() + " · " + quantity(p.getQuantity())
        + (p.getSecurityType() == null ? "" : " · " + p.getSecurityType());
  }

  private String describeOrder(String id) {
    return orderService.findCancellableOrders().stream()
        .filter(o -> String.valueOf(o.getBrokerOrderId()).equals(id))
        .findFirst()
        .map(TelegramMenu::describe)
        .orElse("#" + id);
  }

  static String describe(OrderEntity o) {
    StringBuilder text = new StringBuilder("#").append(o.getBrokerOrderId())
        .append(' ').append(o.getAction())
        .append(' ').append(quantity(o.getQuantity()))
        .append(' ').append(o.getSymbol())
        .append(' ').append(o.getOrderType());
    if (o.getLimitPrice() != null) {
      text.append(" @ ").append(o.getLimitPrice().stripTrailingZeros().toPlainString());
    }
    return text.toString();
  }

  private CommandResult dispatch(Item item, String identifier, long chatId, String user) {
    TradeCommandDto command = new TradeCommandDto(item.command, chatId, "/menu " + item.name());
    command.setIdentifier(identifier);
    command.setRequestedBy(user);
    CommandResult result = commandDispatcher.dispatch(command);
    log.info("AUDIT user={} via=telegram-menu command={} {} -> {}: {}", user, item.command,
        identifier == null ? "" : identifier, result.status(), result.message());
    return result;
  }

  static String startText() {
    return "👋 This is <b>ExecutionEngine</b>'s bot: positions, PnL, orders, account and the engine itself.\n\n"
        + "Tap a section below. Commands that change something ask you to confirm first; trades stay typed: /buy and"
        + " /sell. Send /menu to open this again.";
  }

  static String homeText() {
    return "🧭 <b>ExecutionEngine</b>\nPick a section. Trades stay typed: /buy and /sell.";
  }

  static InlineKeyboardMarkup homeButtons() {
    return markup(List.of(
        List.of(button(Category.PORTFOLIO.label, CAT + Category.PORTFOLIO.name()),
            button(Category.ORDERS.label, CAT + Category.ORDERS.name())),
        List.of(button(Category.ACCOUNT.label, CAT + Category.ACCOUNT.name()),
            button("⚙️ Engine", EngineControlMenu.MENU)),
        List.of(button("📡 Live streams", LiveStreamsMenu.LIST))));
  }

  static String categoryText(Category category) {
    return "<b>" + esc(category.label) + "</b>\n" + esc(category.about);
  }

  static InlineKeyboardMarkup categoryButtons(Category category) {
    List<InlineKeyboardButton> items = category.items.stream()
        .map(i -> button(i.label, switch (i.mode) {
          case RUN -> RUN + i.name();
          case ASK -> ASK + i.name();
          case PICK, PICK_RUN -> PICK + i.name();
        }))
        .toList();
    List<List<InlineKeyboardButton>> rows = new ArrayList<>();
    for (int i = 0; i < items.size(); i += 2) {
      rows.add(items.subList(i, Math.min(i + 2, items.size())));
    }
    rows.add(List.of(button("⬅ Back", HOME)));
    return markup(rows);
  }

  private static InlineKeyboardButton back(Category category) {
    return button("⬅ " + plain(category.label), CAT + category.name());
  }

  static InlineKeyboardButton button(String text, String data) {
    return InlineKeyboardButton.builder().text(text).callbackData(data).build();
  }

  private static InlineKeyboardMarkup rows(List<InlineKeyboardButton> row) {
    return markup(List.of(row));
  }

  static InlineKeyboardMarkup markup(List<List<InlineKeyboardButton>> rows) {
    return InlineKeyboardMarkup.builder()
        .keyboard(rows.stream().map(InlineKeyboardRow::new).toList())
        .build();
  }

  /** A label without its leading emoji. */
  private static String plain(String label) {
    int space = label.indexOf(' ');
    return space > 0 ? label.substring(space + 1) : label;
  }

  private static String quantity(Double quantity) {
    if (quantity == null) {
      return "?";
    }
    return quantity == Math.rint(quantity) ? String.valueOf(quantity.longValue()) : String.valueOf(quantity);
  }

  static String esc(String text) {
    return EngineControlMenu.esc(text);
  }

  private void answer(String callbackId, String popup) {
    try {
      AnswerCallbackQuery.AnswerCallbackQueryBuilder<?, ?> answer =
          AnswerCallbackQuery.builder().callbackQueryId(callbackId);
      if (popup != null && !popup.isBlank()) {
        answer.text(popup.length() > 190 ? popup.substring(0, 190) + "…" : popup);
      }
      telegramClient.execute(answer.build());
    } catch (TelegramApiException e) {
      log.debug("Telegram: could not answer callback {}: {}", callbackId, e.getMessage());
    }
  }

  /** The menu message being changed in place. */
  private final class Screen {
    final long chatId;
    final int messageId;

    Screen(long chatId, int messageId) {
      this.chatId = chatId;
      this.messageId = messageId;
    }

    void show(String html, InlineKeyboardMarkup buttons) {
      try {
        telegramClient.execute(EditMessageText.builder()
            .chatId(chatId)
            .messageId(messageId)
            .text(html)
            .parseMode(ParseMode.HTML)
            .replyMarkup(buttons)
            .build());
      } catch (TelegramApiException e) {
        log.error("Telegram: could not update the menu", e);
      }
    }
  }
}
