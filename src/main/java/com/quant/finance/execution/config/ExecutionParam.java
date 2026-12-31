package com.quant.finance.execution.config;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Optional;
import org.springframework.boot.convert.DurationStyle;

/**
 * The parameters ExecutionEngine reads from the {@code app_param} table (scope EXECUTION). A row overrides the default;
 * without one the engine uses the old {@code application.*} property when it is set, else the default here. Each one
 * takes effect without a restart: an interval from the scheduler's next run, the others on their next use.
 */
public enum ExecutionParam {

  ALERTS_PROCESS_INTERVAL("alerts.processInterval", Kind.DURATION, "1s", "100ms", "1m",
      "application.params.alertProcessorFixedDelay", ChronoUnit.MILLIS,
      "How often queued TradingView alerts are processed"),
  ALERTS_PAIR_LEG_PAUSE("alerts.pairLegPause", Kind.DURATION, "2s", "0s", "30s",
      "application.params.pairTickerThreadSleep", ChronoUnit.MILLIS,
      "Pause between the two legs of a pair alert"),
  IB_CONTRACT_DETAILS_TIMEOUT("ib.contractDetailsTimeout", Kind.DURATION, "1m", "5s", "5m",
      "application.params.contractFutureTimeout", ChronoUnit.SECONDS,
      "How long to wait for IB's contract details before an order is given up"),
  IB_CONNECTION_CHECK_INTERVAL("ib.connectionCheckInterval", Kind.DURATION, "10m", "10s", "1h",
      "application.params.twsConnectionCheckerFixedDelay", ChronoUnit.MILLIS,
      "How often the IB connection is checked"),
  IB_RECONNECT_AFTER("ib.reconnectAfter", Kind.DURATION, "10m", "5s", "1h",
      "application.params.reconnectTriggerDelay", ChronoUnit.MILLIS,
      "Longest wait between IB reconnect attempts (the wait doubles from 5 s up to this)"),
  IB_ERROR_NOTIFY_COOLDOWN("ib.errorNotifyCooldown", Kind.DURATION, "10m", "0s", "24h",
      "application.params.ibNotificationCooldown", ChronoUnit.MILLIS,
      "Least time between two repeated IB error notices in Telegram"),
  POSITIONS_SYNC_INTERVAL("positions.syncInterval", Kind.DURATION, "1m", "10s", "1h",
      "application.params.positionSyncronizerDelay", ChronoUnit.MILLIS,
      "How often positions are requested from IB"),
  KILL_SWITCH_CHECK_INTERVAL("killSwitch.checkInterval", Kind.DURATION, "30s", "5s", "10m",
      "application.params.killSwitchCheckDelay", ChronoUnit.MILLIS,
      "How often kill switch limits and schedules are checked"),
  PROTECTION_CHECK_INTERVAL("protection.checkInterval", Kind.DURATION, "1m", "10s", "10m",
      "application.params.stopCheckDelay", ChronoUnit.MILLIS,
      "How often every position is checked for a working stop"),
  STOP_TRAILER_CHECK_INTERVAL("stopTrailer.checkInterval", Kind.DURATION, "15s", "5s", "5m",
      "application.params.stopTrailDelay", ChronoUnit.MILLIS,
      "How often fixed stops are checked for turning into trailing stops"),
  MARKET_DATA_SNAPSHOT_INTERVAL("marketData.snapshotInterval", Kind.DURATION, "5s", "1s", "1m",
      "application.params.streamSnapshotDelay", ChronoUnit.MILLIS,
      "How often the live price snapshot is sent to stream subscribers"),
  END_OF_DAY_CLOSE_CHECK_INTERVAL("endOfDayClose.checkInterval", Kind.DURATION, "30s", "5s", "30s",
      "application.params.endOfDayDelay", ChronoUnit.MILLIS,
      "How often the end-of-day close checks the time (at most 30 s: the close-out window is 1 min at the least)"),
  TELEGRAM_ENABLED("telegram.enabled", Kind.BOOL, "false", null, null,
      "application.client.telegram.enabled", null,
      "ExecutionEngine's Telegram notifications on or off"),
  TELEGRAM_CHAT_ID("telegram.chatId", Kind.CHAT_ID, "", null, null,
      "application.client.telegram.chatId", null,
      "The Telegram chat notifications go to, and the only one the bot takes commands from"),
  TELEGRAM_TRADE_REPORTS("telegram.tradeReports", Kind.BOOL, "true", null, null, null, null,
      "Telegram report of each closed trade (P&L, %, prices, reason) and the day report after the close"),
  DAILY_REPORT_AFTER_CLOSE("dailyReport.afterClose", Kind.DURATION, "10m", "0s", "3h", null, null,
      "How long after the regular close the day report is sent (trading days only)");

  /** How a value is written and checked. */
  public enum Kind { DURATION, BOOL, CHAT_ID }

  private final String key;
  private final Kind kind;
  private final String defaultValue;
  private final String min;
  private final String max;
  private final String legacyProperty;
  private final ChronoUnit legacyUnit;
  private final String description;

  ExecutionParam(String key, Kind kind, String defaultValue, String min, String max, String legacyProperty,
                 ChronoUnit legacyUnit, String description) {
    this.key = key;
    this.kind = kind;
    this.defaultValue = defaultValue;
    this.min = min;
    this.max = max;
    this.legacyProperty = legacyProperty;
    this.legacyUnit = legacyUnit;
    this.description = description;
  }

  public String key() {
    return key;
  }

  public Kind kind() {
    return kind;
  }

  public String defaultValue() {
    return defaultValue;
  }

  public String min() {
    return min;
  }

  public String max() {
    return max;
  }

  public String legacyProperty() {
    return legacyProperty;
  }

  public String description() {
    return description;
  }

  public static Optional<ExecutionParam> byKey(String key) {
    return Arrays.stream(values()).filter(p -> p.key.equals(key)).findFirst();
  }

  /** An old property's value in this parameter's own notation ("600000" ms becomes "10m"). */
  public String fromLegacy(String raw) {
    if (kind != Kind.DURATION || raw == null || !raw.trim().matches("\\d+")) {
      return raw == null ? null : raw.trim();
    }
    return format(Duration.of(Long.parseLong(raw.trim()), legacyUnit));
  }

  /**
   * {@code value} checked and written the usual way ("15 s" becomes "15s", "TRUE" becomes "true").
   *
   * @throws IllegalArgumentException with a sentence for the user when it is not valid
   */
  public String normalize(String value) {
    String v = value == null ? "" : value.trim();
    switch (kind) {
      case DURATION -> {
        Duration d = parseDuration(v);
        if (d.compareTo(parseDuration(min)) < 0 || d.compareTo(parseDuration(max)) > 0) {
          throw new IllegalArgumentException(key + " must be from " + min + " to " + max + ", not " + v);
        }
        return format(d);
      }
      case BOOL -> {
        if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false")) {
          throw new IllegalArgumentException(key + " must be true or false, not '" + v + "'");
        }
        return v.toLowerCase();
      }
      case CHAT_ID -> {
        if (!v.matches("-?\\d{1,20}|@[A-Za-z0-9_]{5,32}")) {
          throw new IllegalArgumentException(key + " must be a Telegram chat id (digits, - for a group) or"
              + " @channelname, not '" + v + "'");
        }
        return v;
      }
      default -> throw new IllegalStateException(kind.name());
    }
  }

  private Duration parseDuration(String v) {
    try {
      return DurationStyle.detectAndParse(v.replace(" ", ""));
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(key + " must be a duration such as 500ms, 15s, 10m or 1h, not '" + v + "'");
    }
  }

  /** The shortest exact form: 15s, 10m, 1h, 1500ms. */
  static String format(Duration d) {
    long ms = d.toMillis();
    if (ms % 3_600_000 == 0 && ms > 0) {
      return ms / 3_600_000 + "h";
    }
    if (ms % 60_000 == 0 && ms > 0) {
      return ms / 60_000 + "m";
    }
    if (ms % 1000 == 0) {
      return ms / 1000 + "s";
    }
    return ms + "ms";
  }
}
