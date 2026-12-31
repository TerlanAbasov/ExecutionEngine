package com.quant.finance.execution.service;

import com.quant.finance.execution.config.ExecutionParam;
import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.marketdata.MarketHoursService;
import com.quant.finance.execution.marketdata.TradingHours;
import com.quant.finance.execution.model.ClosedTrade;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.ExecutionRepository;
import com.quant.finance.execution.repository.OrderRepository;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Telegram reports on results, switched by app_param telegram.tradeReports.
 * <ul>
 *   <li>When a fill leaves a symbol flat, the trade it closed: side, quantity, % and $ after commission, entry and
 *   exit prices, what closed it and how long it was held. It waits a few seconds for IB's commission report (up to a
 *   minute) and for IB's position to show the symbol flat.</li>
 *   <li>On a trading day, dailyReport.afterClose after the regular close: the trades closed that day, the positions
 *   still open and the account's net liquidation. A restart after that time does not send it again.</li>
 * </ul>
 */
@Slf4j
@Service
public class TradeReportService {

  static final Duration FIRST_CHECK = Duration.ofSeconds(5);
  static final Duration RECHECK = Duration.ofSeconds(5);
  static final int MAX_CHECKS = 12;
  /** How far back fills are read to find where a trade opened. */
  static final Duration HISTORY = Duration.ofDays(60);
  /** A day report is sent from its time until this much later (so a long outage doesn't send yesterday's). */
  static final Duration DAY_REPORT_WINDOW = Duration.ofHours(1);
  private static final int MAX_LISTED = 15;
  private static final DateTimeFormatter DAY =
      DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH);
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("HH:mm 'ET'", Locale.ENGLISH).withZone(TradingHours.NEW_YORK);

  private final ExecutionRepository executions;
  private final OrderRepository orders;
  private final PositionService positions;
  private final AccountService account;
  private final MarketHoursService marketHours;
  private final NotificationService notifications;
  private final AppParamService params;
  private final ZoneId serverZone;
  private final Instant startedAt;
  private final ScheduledExecutorService scheduler;
  /** execIds of closing fills already reported. */
  private final Set<String> reported = Collections.synchronizedSet(Collections.newSetFromMap(
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
          return size() > 1000;
        }
      }));
  private volatile LocalDate lastDayReport;

  @Autowired
  public TradeReportService(ExecutionRepository executions, OrderRepository orders, PositionService positions,
                            AccountService account, MarketHoursService marketHours,
                            NotificationService notifications, AppParamService params) {
    this(executions, orders, positions, account, marketHours, notifications, params, ZoneId.systemDefault(),
        Executors.newSingleThreadScheduledExecutor(r -> {
          Thread thread = new Thread(r, "trade-report");
          thread.setDaemon(true);
          return thread;
        }));
  }

  TradeReportService(ExecutionRepository executions, OrderRepository orders, PositionService positions,
                     AccountService account, MarketHoursService marketHours, NotificationService notifications,
                     AppParamService params, ZoneId serverZone, ScheduledExecutorService scheduler) {
    this.executions = executions;
    this.orders = orders;
    this.positions = positions;
    this.account = account;
    this.marketHours = marketHours;
    this.notifications = notifications;
    this.params = params;
    this.serverZone = serverZone;
    this.scheduler = scheduler;
    this.startedAt = marketHours.now();
  }

  @PreDestroy
  void shutdown() {
    scheduler.shutdownNow();
  }

  // ---- closed trade ------------------------------------------------------------------------------------------

  @EventListener
  public void onFilled(OrderFilledEvent event) {
    if (params.bool(ExecutionParam.TELEGRAM_TRADE_REPORTS)) {
      later(() -> checkClosed(event.brokerOrderId(), 1), FIRST_CHECK);
    }
  }

  private void later(Runnable task, Duration delay) {
    try {
      scheduler.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (RuntimeException e) {
      log.debug("Trade report: not scheduled ({})", e.getMessage());
    }
  }

  /** Reports the trade order {@code brokerOrderId}'s fill closed, once the symbol is flat and IB sent commission. */
  void checkClosed(int brokerOrderId, int check) {
    try {
      Optional<OrderEntity> order = orders.findByBrokerOrderId(brokerOrderId);
      if (order.isEmpty()) {
        return;
      }
      String symbol = order.get().getSymbol();
      Position held = positions.getPositionBySymbol(symbol);
      if (held != null && held.getQuantity() != null && held.getQuantity() != 0) {
        // still open (an entry or a partial close), or IB hasn't sent the new position yet
        if (check < MAX_CHECKS) {
          later(() -> checkClosed(brokerOrderId, check + 1), RECHECK);
        }
        return;
      }
      List<ClosedTrade> trades = TradeLedger.closedTrades(fillsOf(symbol), 0);
      if (trades.isEmpty()) {
        log.info("Trade report: {} is flat but no closed trade was found in its fills", symbol);
        return;
      }
      ClosedTrade trade = trades.get(trades.size() - 1);
      if (!Integer.valueOf(brokerOrderId).equals(trade.closingOrderId()) || reported.contains(trade.lastExecId())) {
        // this fill didn't close it (an entry seen while IB's position list was being refreshed), or already sent
        return;
      }
      if (!trade.commissionComplete() && check < MAX_CHECKS) {
        later(() -> checkClosed(brokerOrderId, check + 1), RECHECK);
        return;
      }
      if (reported.add(trade.lastExecId())) {
        String message = closedMessage(trade);
        log.info("Trade report: {}", message.replace('\n', ' '));
        notifications.notify(message);
      }
    } catch (RuntimeException e) {
      log.error("Trade report for order {} failed", brokerOrderId, e);
    }
  }

  private List<ExecutionEntity> fillsOf(String symbol) {
    return executions.findBySymbolSince(symbol, local(marketHours.now().minus(HISTORY)));
  }

  static String closedMessage(ClosedTrade t) {
    StringBuilder out = new StringBuilder()
        .append(t.win() ? "✅ " : "❌ ").append(t.symbol()).append(" closed · ")
        .append(t.longSide() ? "long " : "short ").append(quantity(t.quantity())).append(" · ")
        .append(percent(t.percent())).append('\n')
        .append("Entry ").append(price(t.entryPrice())).append(" → exit ").append(price(t.exitPrice()))
        .append(" · ").append(t.reason());
    if (t.strategy() != null) {
      out.append(" (").append(t.strategy()).append(')');
    }
    out.append('\n').append("P&L ").append(money(t.net())).append(" after ")
        .append(money(t.commission()).replace("+", "")).append(" commission");
    if (!t.commissionComplete()) {
      out.append(" (IB hasn't reported all of it)");
    }
    out.append('\n').append("Held ").append(held(Duration.between(t.openedAt(), t.closedAt())));
    return out.toString();
  }

  // ---- day report --------------------------------------------------------------------------------------------

  /** Sends the day report once per trading day, dailyReport.afterClose after the regular close. */
  @Scheduled(initialDelay = 60_000, fixedDelay = 30_000)
  public void scheduledDayReport() {
    try {
      dayReportIfDue(marketHours.now());
    } catch (RuntimeException e) {
      log.error("Day report failed", e);
    }
  }

  void dayReportIfDue(Instant now) {
    if (!params.bool(ExecutionParam.TELEGRAM_TRADE_REPORTS)) {
      return;
    }
    Optional<TradingHours.Session> session = marketHours
        .hoursIfKnown(EndOfDayCloseService.REFERENCE, Duration.ofSeconds(2))
        .flatMap(hours -> hours.lastEndedRegular(now));
    if (session.isEmpty()) {
      return;
    }
    LocalDate day = session.get().start().atZone(TradingHours.NEW_YORK).toLocalDate();
    Instant due = session.get().end().plus(params.duration(ExecutionParam.DAILY_REPORT_AFTER_CLOSE));
    if (day.equals(lastDayReport) || now.isBefore(due) || !now.isBefore(due.plus(DAY_REPORT_WINDOW))) {
      return;
    }
    lastDayReport = day;
    if (due.isBefore(startedAt)) {
      log.info("Day report for {} was due before this start ({}); not sent again", day, due);
      return;
    }
    String message = dayMessage(day, tradesClosedOn(day), positions.getAll(), netLiquidation());
    log.info("Day report: {}", message.replace('\n', ' '));
    notifications.notify(message);
  }

  // ---- on request (the bot's /day) ---------------------------------------------------------------------------

  /**
   * While a regular session is open: that trading day so far (fills since midnight New York, pre-market included).
   * Otherwise (after the close, before the open, weekends, holidays): the last trading day in full.
   */
  public String summaryNow() {
    Instant now = marketHours.now();
    Optional<TradingHours> hours = marketHours.hoursIfKnown(EndOfDayCloseService.REFERENCE, Duration.ofSeconds(5));
    Optional<TradingHours.Session> open = hours.flatMap(h -> h.currentOrNextRegular(now))
        .filter(session -> session.contains(now));
    if (open.isPresent()) {
      LocalDate day = open.get().start().atZone(TradingHours.NEW_YORK).toLocalDate();
      String header = "📊 Day so far · " + DAY.format(day) + " · " + TIME.format(now) + " (market open until "
          + TIME.format(open.get().end()) + ")";
      return dayMessage(header, tradesClosedOn(day), positions.getAll(), netLiquidation());
    }
    LocalDate day = hours.flatMap(h -> h.lastEndedRegular(now))
        .map(session -> session.start().atZone(TradingHours.NEW_YORK).toLocalDate())
        .orElseGet(() -> lastDayWithTrades(now));
    return dayMessage("📈 Day report · " + DAY.format(day) + " (full day)", tradesClosedOn(day), positions.getAll(),
        netLiquidation());
  }

  /**
   * When IB's calendar doesn't list the last session (it starts at today): the latest New York day before today on
   * which a trade closed, or else the last weekday before today.
   */
  private LocalDate lastDayWithTrades(Instant now) {
    LocalDate today = now.atZone(TradingHours.NEW_YORK).toLocalDate();
    LocalDateTime since = local(today.minusDays(10).atStartOfDay(TradingHours.NEW_YORK).toInstant());
    LocalDate latest = null;
    for (String symbol : executions.symbolsFilledSince(since)) {
      Position held = positions.getPositionBySymbol(symbol);
      double position = held == null || held.getQuantity() == null ? 0 : held.getQuantity();
      for (ClosedTrade trade : TradeLedger.closedTrades(fillsOf(symbol), position)) {
        LocalDate closed = nyDate(trade.closedAt());
        if (closed.isBefore(today) && (latest == null || closed.isAfter(latest))) {
          latest = closed;
        }
      }
    }
    if (latest != null) {
      return latest;
    }
    LocalDate day = today.minusDays(1);
    while (day.getDayOfWeek().getValue() > 5) {
      day = day.minusDays(1);
    }
    return day;
  }

  private LocalDate nyDate(LocalDateTime serverTime) {
    return serverTime.atZone(serverZone).withZoneSameInstant(TradingHours.NEW_YORK).toLocalDate();
  }

  /** The trades closed on New York day {@code day}, by close time. */
  List<ClosedTrade> tradesClosedOn(LocalDate day) {
    LocalDateTime dayStart = local(day.atStartOfDay(TradingHours.NEW_YORK).toInstant());
    List<ClosedTrade> trades = new ArrayList<>();
    for (String symbol : executions.symbolsFilledSince(dayStart)) {
      Position held = positions.getPositionBySymbol(symbol);
      double now = held == null || held.getQuantity() == null ? 0 : held.getQuantity();
      TradeLedger.closedTrades(fillsOf(symbol), now).stream()
          .filter(t -> !t.closedAt().isBefore(dayStart))
          .filter(t -> nyDate(t.closedAt()).equals(day))
          .forEach(trades::add);
    }
    trades.sort(Comparator.comparing(ClosedTrade::closedAt));
    return trades;
  }

  private BigDecimal netLiquidation() {
    AccountService.AccountValue value = account.getSummary().get("NetLiquidation");
    try {
      return value == null || value.value() == null ? null : new BigDecimal(value.value().trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  static String dayMessage(LocalDate day, List<ClosedTrade> trades, List<Position> open, BigDecimal netLiquidation) {
    return dayMessage("📈 Day report · " + DAY.format(day), trades, open, netLiquidation);
  }

  static String dayMessage(String header, List<ClosedTrade> trades, List<Position> open, BigDecimal netLiquidation) {
    StringBuilder out = new StringBuilder(header).append('\n');
    BigDecimal total = trades.stream().map(ClosedTrade::net).reduce(BigDecimal.ZERO, BigDecimal::add);
    if (trades.isEmpty()) {
      out.append("No trades closed\n");
    } else {
      long wins = trades.stream().filter(ClosedTrade::win).count();
      BigDecimal commission = trades.stream().map(ClosedTrade::commission).reduce(BigDecimal.ZERO, BigDecimal::add);
      out.append("Closed trades: ").append(trades.size()).append(" (").append(wins).append(wins == 1 ? " win, " : " wins, ")
          .append(trades.size() - wins).append(trades.size() - wins == 1 ? " loss" : " losses").append(") · P&L ")
          .append(money(total)).append(" after ").append(money(commission).replace("+", "")).append(" commission\n");
      if (trades.size() > 1) {
        ClosedTrade best = trades.stream().max(Comparator.comparing(ClosedTrade::percent)).orElseThrow();
        ClosedTrade worst = trades.stream().min(Comparator.comparing(ClosedTrade::percent)).orElseThrow();
        out.append("Best ").append(best.symbol()).append(' ').append(percent(best.percent()))
            .append(" · worst ").append(worst.symbol()).append(' ').append(percent(worst.percent())).append('\n');
      }
      trades.stream().limit(MAX_LISTED).forEach(t -> out.append(t.win() ? "✅ " : "❌ ").append(t.symbol())
          .append(t.longSide() ? " long " : " short ").append(quantity(t.quantity())).append(" · ")
          .append(percent(t.percent())).append(" · ").append(money(t.net())).append(" · ").append(t.reason())
          .append('\n'));
      if (trades.size() > MAX_LISTED) {
        out.append("… and ").append(trades.size() - MAX_LISTED).append(" more\n");
      }
    }
    // stock positions only: the engine trades US stocks (a crypto remainder such as 0.00004158 ETH is left out)
    List<Position> held = open.stream()
        .filter(p -> p.getQuantity() != null && p.getQuantity() != 0)
        .filter(p -> p.getSecurityType() == null || "STK".equals(p.getSecurityType()))
        .toList();
    if (held.isEmpty()) {
      out.append("No open positions\n");
    } else {
      out.append("Still open: ");
      List<String> items = new ArrayList<>();
      for (Position p : held) {
        String item = p.getSymbol() + (p.getQuantity() > 0 ? " long " : " short ") + quantity(Math.abs(p.getQuantity()));
        if (p.getUnrealizedPnl() != null && Double.isFinite(p.getUnrealizedPnl())) {
          item += " (unrealized " + money(BigDecimal.valueOf(p.getUnrealizedPnl())) + ")";
        }
        items.add(item);
      }
      out.append(String.join(", ", items)).append('\n');
    }
    if (netLiquidation != null && netLiquidation.signum() > 0) {
      out.append("Net liquidation ").append(money(netLiquidation).replace("+", ""));
      if (!trades.isEmpty()) {
        out.append(" · today's closed P&L is ")
            .append(percent(total.multiply(BigDecimal.valueOf(100)).divide(netLiquidation, 4, RoundingMode.HALF_UP)))
            .append(" of it");
      }
      out.append('\n');
    }
    return out.toString().stripTrailing();
  }

  // ---- formatting --------------------------------------------------------------------------------------------

  private LocalDateTime local(Instant instant) {
    return LocalDateTime.ofInstant(instant, serverZone);
  }

  /** "+$1,234.56" or "−$12.40". */
  static String money(BigDecimal amount) {
    BigDecimal value = amount.setScale(2, RoundingMode.HALF_UP);
    DecimalFormat format = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US));
    return (value.signum() < 0 ? "−$" : "+$") + format.format(value.abs());
  }

  /** "+4.12%" or "−0.64%"; a small loss stays "−0.00%" (the sign is the value's, before rounding). */
  static String percent(BigDecimal value) {
    BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
    return (value.signum() < 0 ? "−" : "+") + rounded.abs().toPlainString() + "%";
  }

  /** At most 4 decimals, no trailing zeros: 49.91, 7.765. */
  static String price(BigDecimal value) {
    return value.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
  }

  static String quantity(double value) {
    return value == Math.rint(value) ? String.valueOf((long) value) : BigDecimal.valueOf(value).stripTrailingZeros()
        .toPlainString();
  }

  /** "1d 3h 12m", "45m", "40s". */
  static String held(Duration duration) {
    long seconds = Math.max(0, duration.getSeconds());
    long days = seconds / 86_400;
    long hours = seconds % 86_400 / 3600;
    long minutes = seconds % 3600 / 60;
    if (days == 0 && hours == 0 && minutes == 0) {
      return seconds + "s";
    }
    StringBuilder out = new StringBuilder();
    if (days > 0) {
      out.append(days).append("d ");
    }
    if (days > 0 || hours > 0) {
      out.append(hours).append("h ");
    }
    return out.append(minutes).append('m').toString();
  }
}
