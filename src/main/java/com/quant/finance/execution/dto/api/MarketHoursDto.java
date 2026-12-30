package com.quant.finance.execution.dto.api;

import com.quant.finance.execution.marketdata.TradingHours;
import java.time.Instant;
import java.util.List;

/**
 * A stock's sessions from IB, holidays and half-days included. regular is IB's liquidHours (09:30–16:00 New York on
 * an ordinary day), extended its tradingHours (pre-market to after-hours). Sessions are listed from the one open now
 * (or the next) for the coming days; times are ISO-8601 instants, timeZone is the exchange's.
 * nextRegularOpen/nextRegularClose are the regular session open now, else the next one (null when IB listed none).
 */
public record MarketHoursDto(String symbol, String timeZone, Instant asOf, boolean regularOpen, boolean extendedOpen,
                             Instant nextRegularOpen, Instant nextRegularClose, List<SessionDto> regular,
                             List<SessionDto> extended) {

  /** One session: start inclusive, end exclusive. */
  public record SessionDto(Instant start, Instant end) {
    static SessionDto of(TradingHours.Session s) {
      return new SessionDto(s.start(), s.end());
    }
  }

  public static MarketHoursDto of(String symbol, TradingHours hours, Instant now) {
    var next = hours.currentOrNextRegular(now);
    return new MarketHoursDto(symbol, hours.zone().getId(), now, hours.regularOpen(now), hours.extendedOpen(now),
        next.map(TradingHours.Session::start).orElse(null), next.map(TradingHours.Session::end).orElse(null),
        upcoming(hours.regular(), now), upcoming(hours.extended(), now));
  }

  private static List<SessionDto> upcoming(List<TradingHours.Session> sessions, Instant now) {
    return sessions.stream().filter(s -> s.end().isAfter(now)).map(SessionDto::of).toList();
  }
}
