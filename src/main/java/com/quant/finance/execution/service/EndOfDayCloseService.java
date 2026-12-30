package com.quant.finance.execution.service;

import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.dto.api.EndOfDayCloseDto;
import com.quant.finance.execution.dto.api.EndOfDayCloseRequest;
import com.quant.finance.execution.entity.EndOfDayCloseEntity;
import com.quant.finance.execution.marketdata.MarketHoursService;
import com.quant.finance.execution.marketdata.TradingHours;
import com.quant.finance.execution.model.Position;
import com.quant.finance.execution.repository.EndOfDayCloseRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Closes every stock position shortly before the regular close, on the days it is switched on, so nothing is held to
 * the next day. The close time comes from IB (half-days included): the regular session's end less
 * {@code minutesBeforeClose}. From then until the end of that day new entries are refused, so a strategy can't open a
 * position again after the close-out; exits are always allowed. Each trading day is closed once (checked every 30 s).
 */
@Slf4j
@Service
public class EndOfDayCloseService {

  /** The US stock market's calendar: every traded symbol is a US stock. */
  static final String REFERENCE = "SPY";
  static final String ACTOR = "end-of-day close";
  private static final Duration HOURS_WAIT = Duration.ofSeconds(10);
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("HH:mm 'ET'", Locale.ENGLISH).withZone(TradingHours.NEW_YORK);

  private final EndOfDayCloseRepository repository;
  private final MarketHoursService marketHours;
  private final PositionService positionService;
  private final PositionCloseService positionCloseService;
  private final NotificationService notificationService;
  @Lazy
  @Autowired
  private IBClient ibClient;
  /** The trading day a "can't close: IB not connected" warning was last sent for. */
  private volatile LocalDate warnedDisconnected;

  public EndOfDayCloseService(EndOfDayCloseRepository repository, MarketHoursService marketHours,
                              PositionService positionService, PositionCloseService positionCloseService,
                              NotificationService notificationService) {
    this.repository = repository;
    this.marketHours = marketHours;
    this.positionService = positionService;
    this.positionCloseService = positionCloseService;
    this.notificationService = notificationService;
  }

  /** Today's regular session in New York, or the next one, from IB; empty when IB's hours are unknown. */
  Optional<TradingHours.Session> session(Instant now) {
    return marketHours.hoursIfKnown(REFERENCE, HOURS_WAIT).flatMap(h -> h.currentOrNextRegular(now));
  }

  @Transactional(readOnly = true)
  public EndOfDayCloseDto get() {
    EndOfDayCloseEntity setting = setting();
    Optional<TradingHours.Session> session = session(marketHours.now());
    return EndOfDayCloseDto.of(setting,
        session.map(s -> closeAt(s, setting)).orElse(null), session.map(TradingHours.Session::end).orElse(null));
  }

  @Transactional
  public EndOfDayCloseDto update(EndOfDayCloseRequest request, String user) {
    EndOfDayCloseEntity setting = setting();
    boolean was = setting.isEnabled();
    setting.setEnabled(request.enabled());
    setting.setMinutesBeforeClose(request.minutesBeforeClose());
    setting.setUpdatedBy(user);
    repository.save(setting);
    log.info("End-of-day close {} by {}: {} min before the regular close", request.enabled() ? "ON" : "OFF", user,
        request.minutesBeforeClose());
    if (was != request.enabled()) {
      notificationService.notify(request.enabled()
          ? "🌙 End-of-day close ON (by " + user + "): every stock position is closed " + request.minutesBeforeClose()
              + " min before the regular close, and no new positions open after that."
          : "🌙 End-of-day close OFF (by " + user + "): positions may be held overnight.");
    }
    return get();
  }

  /**
   * Why an entry may not go out now: the end-of-day close is on and today's positions were closed (or are about to
   * be). Exits ({@code closes}) are never refused.
   */
  public Optional<String> entryRefusal(String symbol, boolean closes) {
    if (closes) {
      return Optional.empty();
    }
    EndOfDayCloseEntity setting = repository.findById(1).orElse(null);
    if (setting == null || !setting.isEnabled()) {
      return Optional.empty();
    }
    Instant now = marketHours.now();
    LocalDate today = now.atZone(TradingHours.NEW_YORK).toLocalDate();
    Optional<TradingHours.Session> todays = marketHours.hoursIfKnown(REFERENCE, HOURS_WAIT).flatMap(h ->
        h.regular().stream().filter(s -> day(s).equals(today)).findFirst());
    if (todays.isPresent() && !now.isBefore(closeAt(todays.get(), setting))) {
      return Optional.of("Entry in " + symbol + " not sent: the end-of-day close is on, positions are closed from "
          + TIME.format(closeAt(todays.get(), setting)) + " and none open again until the next trading day");
    }
    return Optional.empty();
  }

  @Scheduled(initialDelayString = "${application.params.endOfDayInitialDelay:60000}",
      fixedDelayString = "${application.params.endOfDayDelay:30000}")
  public void scheduled() {
    try {
      run(marketHours.now());
    } catch (RuntimeException e) {
      log.error("End-of-day close: check failed", e);
    }
  }

  /** Closes the positions once per trading day when {@code now} is between the close-out time and the close. */
  @Transactional
  public synchronized void run(Instant now) {
    EndOfDayCloseEntity setting = repository.findById(1).orElse(null);
    if (setting == null || !setting.isEnabled()) {
      return;
    }
    Optional<TradingHours.Session> session = session(now);
    if (session.isEmpty()) {
      return;
    }
    TradingHours.Session s = session.get();
    Instant closeAt = closeAt(s, setting);
    LocalDate day = day(s);
    if (now.isBefore(closeAt) || !now.isBefore(s.end()) || day.equals(setting.getLastRunDate())) {
      return;
    }
    if (ibClient == null || !ibClient.isConnected()) {
      if (!day.equals(warnedDisconnected)) {
        warnedDisconnected = day;
        notificationService.notify("🚨 End-of-day close: IB is not connected, positions could not be closed at "
            + TIME.format(closeAt) + ". Retrying until the close; close them by hand if it stays down.");
      }
      log.warn("End-of-day close: IB not connected; retrying");
      return;
    }
    List<String> results = new ArrayList<>();
    for (Position position : positionService.getAll()) {
      if (position.getQuantity() == null || position.getQuantity() == 0
          || !"STK".equals(position.getSecurityType())) {
        continue;
      }
      try {
        results.add(positionCloseService.close(position.getSymbol(), ACTOR));
      } catch (RuntimeException e) {
        log.error("End-of-day close of {} failed", position.getSymbol(), e);
        results.add("Failed " + position.getSymbol() + ": " + e.getMessage());
      }
    }
    setting.setLastRunDate(day);
    repository.save(setting);
    String header = "🌙 End-of-day close at " + TIME.format(closeAt) + " (regular close " + TIME.format(s.end()) + ")";
    String message = results.isEmpty() ? header + ": no open stock positions."
        : header + ":\n" + String.join("\n", results);
    log.info(message);
    notificationService.notify(message);
  }

  private static Instant closeAt(TradingHours.Session session, EndOfDayCloseEntity setting) {
    return session.end().minusSeconds(60L * setting.getMinutesBeforeClose());
  }

  private static LocalDate day(TradingHours.Session session) {
    return session.start().atZone(TradingHours.NEW_YORK).toLocalDate();
  }

  private EndOfDayCloseEntity setting() {
    return repository.findById(1).orElseGet(() -> repository.save(new EndOfDayCloseEntity()));
  }
}
