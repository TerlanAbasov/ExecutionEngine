package com.quant.finance.execution.service;

import com.ib.client.OrderType;
import com.ib.client.Types.Action;
import com.ib.client.Types.TimeInForce;
import com.quant.finance.execution.dto.api.ManualOrderRequest;
import com.quant.finance.execution.dto.api.OrderDto;
import com.quant.finance.execution.model.Position;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery;
import org.telegram.telegrambots.meta.api.methods.ParseMode;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText;
import org.telegram.telegrambots.meta.api.objects.CallbackQuery;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

/**
 * Manual trades typed to the bot, each confirmed with ✅ before anything is sent:
 *
 * <pre>
 * /buy  SYMBOL QTY [lmt PRICE] [sl PRICE] [tp PRICE] [gtc]
 * /sell SYMBOL QTY [lmt PRICE] [sl PRICE] [tp PRICE] [gtc]
 * /close SYMBOL
 * </pre>
 *
 * A buy or sell is a manual order (ManualOrderService): MKT, or LMT with {@code lmt}; {@code sl} and {@code tp} make
 * it a bracket with a stop-loss and a take profit. /close closes the whole position at market. The older strategy
 * form, {@code /buy SYMBOL STRATEGY ...}, is left to CommandParser. Callback data: {@code tr:ok:ID} and
 * {@code tr:no:ID}; a ✅ answers only for {@link #CONFIRM_TTL}.
 */
@Slf4j
@Component
public class TelegramTradeFlow {

  static final String PREFIX = "tr:";
  static final String OK = PREFIX + "ok:";
  static final String NO = PREFIX + "no:";
  static final Duration CONFIRM_TTL = Duration.ofMinutes(2);
  private static final SecureRandom RANDOM = new SecureRandom();

  static final String USAGE = "<b>Manual trades</b> (each asks ✅ first)\n"
      + "<code>/buy SYMBOL QTY</code> market buy\n"
      + "<code>/buy SYMBOL QTY lmt 185.5</code> limit buy\n"
      + "<code>/buy SYMBOL QTY sl 180 tp 200</code> with stop-loss and take profit\n"
      + "<code>/sell SYMBOL QTY ...</code> the same, selling (or shorting)\n"
      + "<code>/close SYMBOL</code> close the whole position at market\n"
      + "Add <code>gtc</code> to keep a limit order past today. A stop-loss is GTC and protects the position; "
      + "without one the stop check reminds you to add it.";

  /** What waits for its ✅: an order or a close. */
  record Pending(ManualOrderRequest order, String closeSymbol, Instant askedAt) {
  }

  /** A typed trade that couldn't be read; the message says why. */
  static final class UsageException extends IllegalArgumentException {
    UsageException(String message) {
      super(message);
    }
  }

  private final TelegramClient telegramClient;
  private final ManualOrderService manualOrderService;
  private final PositionCloseService positionCloseService;
  private final PositionService positionService;
  private final Clock clock;
  private final Map<String, Pending> pending = new ConcurrentHashMap<>();

  @Autowired
  public TelegramTradeFlow(TelegramClient telegramClient, ManualOrderService manualOrderService,
                           PositionCloseService positionCloseService, PositionService positionService) {
    this(telegramClient, manualOrderService, positionCloseService, positionService, Clock.systemUTC());
  }

  TelegramTradeFlow(TelegramClient telegramClient, ManualOrderService manualOrderService,
                    PositionCloseService positionCloseService, PositionService positionService, Clock clock) {
    this.telegramClient = telegramClient;
    this.manualOrderService = manualOrderService;
    this.positionCloseService = positionCloseService;
    this.positionService = positionService;
    this.clock = clock;
  }

  public static boolean isCallback(String data) {
    return data != null && data.startsWith(PREFIX);
  }

  /**
   * A typed /buy, /sell or /close: asks ✅ for it, or answers with the usage when it can't be read.
   *
   * @return false when the text is not one of these (or is the strategy form of /buy and /sell)
   */
  public boolean handleTyped(long chatId, String text, String user) {
    String[] parts = text.trim().split("\\s+");
    String command = parts[0].toLowerCase(Locale.ROOT).replaceFirst("@.*$", "");
    if (!command.equals("/buy") && !command.equals("/sell") && !command.equals("/close")) {
      return false;
    }
    if ((command.equals("/buy") || command.equals("/sell")) && parts.length >= 3 && !isNumber(parts[2])) {
      return false; // /buy SYMBOL STRATEGY ...: a strategy signal
    }
    try {
      Pending request = command.equals("/close")
          ? new Pending(null, parseClose(parts), clock.instant())
          : new Pending(parseOrder(command.equals("/buy") ? Action.BUY : Action.SELL, parts), null, clock.instant());
      String id = newId();
      pending.put(id, request);
      log.info("AUDIT user={} typed {} -> asking to confirm {} ({})", user, text, describe(request), id);
      send(chatId, "❓ <b>" + TelegramMenu.esc(describe(request)) + "?</b>\n" + TelegramMenu.esc(warning(request)),
          TelegramMenu.markup(List.of(List.of(
              TelegramMenu.button("✅ Confirm", OK + id), TelegramMenu.button("❌ Cancel", NO + id)))));
    } catch (UsageException e) {
      log.info("AUDIT user={} typed {} -> not understood: {}", user, text, e.getMessage());
      send(chatId, "⚠️ " + TelegramMenu.esc(e.getMessage()) + "\n\n" + USAGE, null);
    }
    return true;
  }

  /** A press of ✅ or ❌ under a trade question. */
  public void onCallback(CallbackQuery callback, String user) {
    String data = callback.getData();
    boolean ok = data.startsWith(OK);
    String id = data.substring(ok ? OK.length() : NO.length());
    Pending request = pending.remove(id);
    long chatId = callback.getMessage().getChatId();
    int messageId = callback.getMessage().getMessageId();
    String result;
    if (request == null) {
      result = "⌛ That trade was already answered or has expired. Type it again.";
    } else if (!ok) {
      result = "❌ Cancelled: " + describe(request);
      log.info("AUDIT user={} cancelled {}", user, describe(request));
    } else if (Duration.between(request.askedAt(), clock.instant()).compareTo(CONFIRM_TTL) > 0) {
      result = "⌛ That question has expired: " + describe(request) + ". Type it again.";
    } else {
      result = run(request, user);
    }
    edit(chatId, messageId, TelegramMenu.esc(result));
    answer(callback.getId());
  }

  private String run(Pending request, String user) {
    try {
      if (request.closeSymbol() != null) {
        String sent = positionCloseService.close(request.closeSymbol(), user);
        log.info("AUDIT user={} via=telegram closed {}: {}", user, request.closeSymbol(), sent);
        return "🔻 " + sent;
      }
      OrderDto order = manualOrderService.place(request.order(), user);
      log.info("AUDIT user={} via=telegram placed manual order {}: {}", user, order.brokerOrderId(),
          describe(request));
      return "✅ Order " + order.brokerOrderId() + " saved: " + describe(request)
          + ". It is being sent to IB; fills are reported here.";
    } catch (PositionCloseService.CloseRefusedException | ManualOrderService.OrderRefusedException e) {
      log.warn("AUDIT user={} via=telegram {} refused: {}", user, describe(request), e.getMessage());
      return "❌ Refused: " + e.getMessage();
    } catch (ResponseStatusException e) {
      log.warn("AUDIT user={} via=telegram {} refused: {}", user, describe(request), e.getReason());
      return "❌ " + e.getReason();
    } catch (RuntimeException e) {
      log.error("Telegram trade {} failed", describe(request), e);
      return "❌ Failed: " + e.getMessage();
    }
  }

  /** {@code /buy SYMBOL QTY [lmt P] [sl P] [tp P] [gtc|day]}. */
  static ManualOrderRequest parseOrder(Action side, String[] parts) {
    if (parts.length < 3) {
      throw new UsageException("Give a symbol and a quantity.");
    }
    String symbol = parts[1].toUpperCase(Locale.ROOT);
    double quantity = number(parts[2], "quantity");
    if (quantity <= 0 || quantity != Math.rint(quantity)) {
      throw new UsageException("The quantity must be a whole number of shares above 0.");
    }
    BigDecimal limit = null;
    BigDecimal stopLoss = null;
    BigDecimal takeProfit = null;
    TimeInForce tif = TimeInForce.DAY;
    for (int i = 3; i < parts.length; i++) {
      String word = parts[i].toLowerCase(Locale.ROOT);
      switch (word) {
        case "gtc" -> tif = TimeInForce.GTC;
        case "day" -> tif = TimeInForce.DAY;
        case "lmt", "limit", "sl", "stop", "tp" -> {
          if (i + 1 >= parts.length) {
            throw new UsageException("'" + parts[i] + "' needs a price after it.");
          }
          BigDecimal price = BigDecimal.valueOf(number(parts[++i], word + " price"));
          if (price.signum() <= 0) {
            throw new UsageException("Prices must be above 0.");
          }
          switch (word) {
            case "lmt", "limit" -> limit = price;
            case "sl", "stop" -> stopLoss = price;
            default -> takeProfit = price;
          }
        }
        default -> throw new UsageException("I don't know '" + parts[i] + "'.");
      }
    }
    return new ManualOrderRequest(symbol, side, quantity, limit != null ? OrderType.LMT : OrderType.MKT, limit, null,
        tif, null, stopLoss, takeProfit);
  }

  private String parseClose(String[] parts) {
    if (parts.length != 2) {
      throw new UsageException("Give the symbol to close, e.g. /close AAPL.");
    }
    String symbol = parts[1].toUpperCase(Locale.ROOT);
    Position position = positionService.getPositionBySymbol(symbol);
    if (position == null || position.getQuantity() == null || position.getQuantity() == 0) {
      throw new UsageException("There is no open " + symbol + " position.");
    }
    return symbol;
  }

  static String describe(Pending request) {
    if (request.closeSymbol() != null) {
      return "Close the whole " + request.closeSymbol() + " position at market";
    }
    ManualOrderRequest o = request.order();
    StringBuilder text = new StringBuilder()
        .append(o.side()).append(' ').append((long) o.quantity().doubleValue()).append(' ').append(o.symbol())
        .append(' ').append(o.orderType());
    if (o.limitPrice() != null) {
      text.append(" @ ").append(o.limitPrice().stripTrailingZeros().toPlainString());
    }
    text.append(' ').append(o.tif());
    if (o.stopLossPrice() != null) {
      text.append(", stop-loss ").append(o.stopLossPrice().stripTrailingZeros().toPlainString());
    }
    if (o.takeProfitPrice() != null) {
      text.append(", take profit ").append(o.takeProfitPrice().stripTrailingZeros().toPlainString());
    }
    return text.toString();
  }

  private static String warning(Pending request) {
    if (request.closeSymbol() != null) {
      return "Its working orders are cancelled first.";
    }
    return request.order().stopLossPrice() == null
        ? "No stop-loss: add sl PRICE to protect the position."
        : "Sent as a bracket: the stop-loss and take profit stay working (GTC) until one of them fills.";
  }

  private static boolean isNumber(String text) {
    try {
      Double.parseDouble(text);
      return true;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private static double number(String text, String what) {
    try {
      return Double.parseDouble(text);
    } catch (NumberFormatException e) {
      throw new UsageException("'" + text + "' is not a valid " + what + ".");
    }
  }

  private String newId() {
    pending.values().removeIf(p -> Duration.between(p.askedAt(), clock.instant()).compareTo(CONFIRM_TTL) > 0);
    byte[] bytes = new byte[6];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }

  Optional<Pending> pendingFor(String id) {
    return Optional.ofNullable(pending.get(id));
  }

  private void send(long chatId, String html, InlineKeyboardMarkup buttons) {
    try {
      telegramClient.execute(SendMessage.builder().chatId(chatId).text(html).parseMode(ParseMode.HTML)
          .replyMarkup(buttons).build());
    } catch (TelegramApiException e) {
      log.error("Telegram: could not send the trade question", e);
    }
  }

  private void edit(long chatId, int messageId, String html) {
    try {
      telegramClient.execute(EditMessageText.builder().chatId(chatId).messageId(messageId).text(html)
          .parseMode(ParseMode.HTML).build());
    } catch (TelegramApiException e) {
      log.error("Telegram: could not update the trade question", e);
    }
  }

  private void answer(String callbackId) {
    try {
      telegramClient.execute(AnswerCallbackQuery.builder().callbackQueryId(callbackId).build());
    } catch (TelegramApiException e) {
      log.debug("Telegram: could not answer callback {}: {}", callbackId, e.getMessage());
    }
  }
}
