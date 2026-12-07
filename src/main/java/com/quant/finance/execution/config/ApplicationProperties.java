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
