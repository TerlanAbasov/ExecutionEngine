package com.quant.finance.execution.marketdata;

import com.ib.client.ContractDetails;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * A contract's sessions as IB reports them: {@code liquidHours} is the regular session, {@code tradingHours} the whole
 * day IB trades it (pre-market to after-hours), both in the contract's time zone, holidays and half-days included.
 *
 * <p>IB's format is one day per {@code ;}: {@code 20261230:0930-20261230:1600} (or the older
 * {@code 20261230:0930-1600,1700-1800}), and {@code 20261231:CLOSED} for a day without a session.
 */
public record TradingHours(ZoneId zone, List<Session> regular, List<Session> extended) {

  public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
  private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmm");

  /** One session, from {@code start} (inclusive) to {@code end} (exclusive). */
  public record Session(Instant start, Instant end) {
    public boolean contains(Instant time) {
      return !time.isBefore(start) && time.isBefore(end);
    }
  }

  public static TradingHours of(ContractDetails details) {
    ZoneId zone = zone(details.timeZoneId());
    return new TradingHours(zone, parse(details.liquidHours(), zone), parse(details.tradingHours(), zone));
  }

  /** The regular session is open at {@code time}. */
  public boolean regularOpen(Instant time) {
    return regular.stream().anyMatch(s -> s.contains(time));
  }

  /** Some session (pre-market, regular or after-hours) is open at {@code time}. */
  public boolean extendedOpen(Instant time) {
    return extended.stream().anyMatch(s -> s.contains(time)) || regularOpen(time);
  }

  /** The regular session open at {@code time}, else the next one; empty when IB listed none. */
  public Optional<Session> currentOrNextRegular(Instant time) {
    return regular.stream().filter(s -> s.end().isAfter(time)).min(Comparator.comparing(Session::start));
  }

  /** Whether IB's calendar reaches {@code time}: some listed session ends after it (so a closed day is known). */
  public boolean covers(Instant time) {
    return regular.stream().anyMatch(s -> s.end().isAfter(time)) || extended.stream().anyMatch(s -> s.end().isAfter(time));
  }

  /** The latest regular session that has ended by {@code time} (today's, after the close), if IB listed it. */
  public Optional<Session> lastEndedRegular(Instant time) {
    return regular.stream().filter(s -> !s.end().isAfter(time)).max(Comparator.comparing(Session::end));
  }

  static ZoneId zone(String id) {
    if (id == null || id.isBlank()) {
      return NEW_YORK;
    }
    try {
      return ZoneId.of(id.trim());
    } catch (DateTimeException e) {
      return NEW_YORK;
    }
  }

  static List<Session> parse(String spec, ZoneId zone) {
    List<Session> sessions = new ArrayList<>();
    if (spec == null || spec.isBlank()) {
      return sessions;
    }
    for (String item : spec.split(";")) {
      item = item.trim();
      int colon = item.indexOf(':');
      if (colon < 0 || item.endsWith("CLOSED")) {
        continue;
      }
      try {
        LocalDate day = LocalDate.parse(item.substring(0, colon), DAY);
        for (String range : item.substring(colon + 1).split(",")) {
          String[] ends = range.trim().split("-");
          if (ends.length != 2) {
            continue;
          }
          Instant start = at(ends[0], day, zone);
          Instant end = at(ends[1], day, zone);
          if (!end.isAfter(start)) {
            end = end.plusSeconds(24 * 3600); // the old format's overnight session: it ends the next day
          }
          sessions.add(new Session(start, end));
        }
      } catch (RuntimeException e) {
        // an item IB wrote some other way: skip it rather than lose the whole day list
      }
    }
    sessions.sort(Comparator.comparing(Session::start));
    return List.copyOf(sessions);
  }

  /** {@code HHmm} on {@code day}, or {@code yyyyMMdd:HHmm}. */
  private static Instant at(String text, LocalDate day, ZoneId zone) {
    String t = text.trim();
    int colon = t.indexOf(':');
    LocalDate date = colon < 0 ? day : LocalDate.parse(t.substring(0, colon), DAY);
    LocalTime time = LocalTime.parse(colon < 0 ? t : t.substring(colon + 1), TIME);
    return date.atTime(time).atZone(zone).toInstant();
  }
}
