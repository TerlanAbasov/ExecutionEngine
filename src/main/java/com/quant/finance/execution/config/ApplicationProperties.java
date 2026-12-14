package com.quant.finance.execution.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Getter
@ConfigurationProperties(prefix = "application")
@Configuration
public class ApplicationProperties {

  private final Client client = new Client();
  private final Account account = new Account();
  private final Params params = new Params();
  private final Security security = new Security();
  private final Engine engine = new Engine();
  private final MarketData marketData = new MarketData();

  /** IB market data served to DecisionEngine (historical bars, live bars, latest prices). */
  @Getter
  @Setter
  public static class MarketData {
    /** IB market data type: 1 real-time, 2 frozen, 3 delayed, 4 delayed-frozen. */
    private int marketDataType = 1;
    /** true: regular trading hours only; false: include pre/post-market bars (as Alpaca's bars do). */
    private boolean useRth = false;
    /** How long one IB historical request may take before it is cancelled. */
    private int historicalTimeoutSeconds = 60;
    /** How long a latest-price snapshot may take. */
    private int snapshotTimeoutSeconds = 10;
    /** Historical requests allowed per window: IB soft-throttles bursts and refuses outright pacing violations. */
    private int maxRequestsPerWindow = 50;
    private int windowSeconds = 60;
    /** After a pacing violation, wait this long and retry (at most pacingRetries times). */
    private int pacingRetryDelaySeconds = 30;
    private int pacingRetries = 2;
    /** Widest from/to range one /bars call may ask for at 1Min (one IB request per day of it). */
    private int maxIntradayDaysPerCall = 10;
    /** Most streams open at once (one IB market data line each); keep it below the account's line limit. */
    private int maxStreams = 50;
    /** A forming bar counts as closed this long after its end when IB sent no newer bar by then. */
    private int closeGraceSeconds = 2;
    /** Feed events kept for replay to a client that reconnects (Last-Event-ID). */
    private int replayBufferEvents = 20_000;
    /** With no client on the feed for this long, the subscriptions lapse and the streams are cancelled. */
    private int leaseGraceSeconds = 300;
    /** During regular hours, a stream with no update for this long while others are updating is restarted. */
    private int staleAfterSeconds = 300;
    /** A stream's last price stands in for a snapshot while it is at most this old. */
    private int streamPriceMaxAgeSeconds = 60;
    /** First wait before reopening a failed stream; doubles on each failure up to resubscribeMaxDelaySeconds. */
    private int resubscribeDelaySeconds = 5;
    private int resubscribeMaxDelaySeconds = 600;
  }

  /**
   * API security. Users log in through DecisionEngine, which signs HS256 tokens with the same secret; this app
   * checks those tokens and looks every user up in DecisionEngine's app_user table (enabled flag and role).
   */
  @Getter
  @Setter
  public static class Security {
    /** Must equal DecisionEngine's application.security.jwt-secret (>= 32 bytes). */
    private String jwtSecret;
    /** The "iss" claim DecisionEngine writes into its tokens. */
    private String issuer = "decision-engine";
    /** Subject of DecisionEngine's own service tokens (auto-trading calls, no user behind them). */
    private String serviceSubject = "decision-engine";
    /** Shared secret TradingView must send in the alert body ("secret") or as ?token=. Blank leaves the hook open. */
    private String webhookSecret;
    /** How long a looked-up user (role, enabled) is cached before app_user is read again. */
    private long userCacheSeconds = 30;
    private final UserStore userStore = new UserStore();

    /**
     * Where DecisionEngine's app_user table lives. With a blank url the app's own datasource is used
     * (prod: both apps share one database); otherwise a small separate read-only pool is opened.
     */
    @Getter
    @Setter
    public static class UserStore {
      private String url;
      private String username;
      private String password;
      /** Schema holding app_user, e.g. public or engine. */
      private String schema = "public";
    }
  }

  @Getter
  @Setter
  public static class Engine {
    /** systemd unit restarted/stopped/started by the engine commands. */
    private String serviceName = "execution-engine";
    /** Oneshot systemd unit that runs deploy.sh (pull main, build, restart); started by the deploy command. */
    private String deployServiceName = "deploy-execution-engine";
  }

  @Getter
  @Setter
  public static class Client {

    private final Telegram telegram = new Telegram();
    private final Gateway gateway = new Gateway();

    @Setter
    @Getter
    public static class Telegram {
      private String url;
      private String token;
      private String chatId;
      private String botUsername;
      private boolean enabled;
    }

    @Setter
    @Getter
    public static class Gateway {
      private String host;
      private Integer port;
      private Integer id;
    }

  }

  @Setter
  @Getter
  public static class Account {
    private String id;
  }

  @Setter
  @Getter
  public static class Params {
    private Long pairTickerThreadSleep;
    private Integer contractFutureTimeout;
    private Long startUpDelay;
    private Long ibNotificationCooldown;
    private Long reconnectTriggerDelay;
  }

}
