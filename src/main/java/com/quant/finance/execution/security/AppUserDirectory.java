package com.quant.finance.execution.security;

import com.quant.finance.execution.config.ApplicationProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads accounts from DecisionEngine's app_user table — the one user store for both apps. Only username, role and
 * enabled are read (never the password hash): logging in happens in DecisionEngine, this app only needs to know that
 * the token's user still exists, is enabled, and which role they have right now. Results are cached briefly so a
 * disabled user or a role change takes effect within application.security.user-cache-seconds.
 */
@Slf4j
@Component
public class AppUserDirectory {

  /** An account as this app sees it. role is ADMIN or USER, exactly as DecisionEngine stores it. */
  public record AppUser(String username, String role, boolean enabled) {
  }

  private record Cached(Optional<AppUser> user, Instant loadedAt) {
  }

  private static final Pattern SCHEMA_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  private final JdbcTemplate jdbc;
  private final HikariDataSource ownPool;
  private final String query;
  private final long cacheSeconds;
  private final Clock clock;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();

  @Autowired
  public AppUserDirectory(ApplicationProperties properties, DataSource appDataSource) {
    this(properties, appDataSource, Clock.systemUTC());
  }

  AppUserDirectory(ApplicationProperties properties, DataSource appDataSource, Clock clock) {
    ApplicationProperties.Security.UserStore store = properties.getSecurity().getUserStore();
    if (StringUtils.isBlank(store.getUrl())) {
      this.ownPool = null;
      this.jdbc = new JdbcTemplate(appDataSource);
      log.info("Users are read from app_user in schema '{}' of this app's own database", store.getSchema());
    } else {
      this.ownPool = userStorePool(store);
      this.jdbc = new JdbcTemplate(ownPool);
      log.info("Users are read from app_user in schema '{}' at {}", store.getSchema(), store.getUrl());
    }
    String schema = store.getSchema();
    if (schema == null || !SCHEMA_NAME.matcher(schema).matches()) {
      throw new IllegalStateException("application.security.user-store.schema is not a valid schema name: " + schema);
    }
    this.query = "SELECT username, role, enabled FROM " + schema + ".app_user WHERE username = ?";
    this.cacheSeconds = properties.getSecurity().getUserCacheSeconds();
    this.clock = clock;
  }

  /** Test seam: query through the given template instead of a real database. */
  AppUserDirectory(JdbcTemplate jdbc, String schema, long cacheSeconds, Clock clock) {
    this.ownPool = null;
    this.jdbc = jdbc;
    this.query = "SELECT username, role, enabled FROM " + schema + ".app_user WHERE username = ?";
    this.cacheSeconds = cacheSeconds;
    this.clock = clock;
  }

  /** The account with this username, or empty when app_user has no such row. */
  public Optional<AppUser> find(String username) {
    if (StringUtils.isBlank(username)) {
      return Optional.empty();
    }
    Instant now = clock.instant();
    Cached cached = cache.get(username);
    if (cached != null && cached.loadedAt().plusSeconds(cacheSeconds).isAfter(now)) {
      return cached.user();
    }
    List<AppUser> rows = jdbc.query(query,
        (rs, i) -> new AppUser(rs.getString("username"), rs.getString("role"), rs.getBoolean("enabled")),
        username);
    Optional<AppUser> user = rows.stream().findFirst();
    cache.put(username, new Cached(user, now));
    return user;
  }

  @PreDestroy
  void close() {
    if (ownPool != null) {
      ownPool.close();
    }
  }

  private static HikariDataSource userStorePool(ApplicationProperties.Security.UserStore store) {
    HikariConfig config = new HikariConfig();
    config.setPoolName("UserStorePool");
    config.setJdbcUrl(store.getUrl());
    config.setUsername(store.getUsername());
    config.setPassword(store.getPassword());
    config.setMaximumPoolSize(2);
    config.setMinimumIdle(0);
    config.setReadOnly(true);
    // don't fail startup if DecisionEngine's database is briefly unreachable; requests will fail until it is back
    config.setInitializationFailTimeout(-1);
    return new HikariDataSource(config);
  }
}
