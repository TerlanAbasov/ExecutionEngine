package com.quant.finance.execution.service;

import com.quant.finance.execution.config.ExecutionParam;
import com.quant.finance.execution.dto.api.AppParamDto;
import com.quant.finance.execution.entity.AppParamEntity;
import com.quant.finance.execution.repository.AppParamRepository;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * ExecutionEngine's runtime parameters ({@link ExecutionParam}): rows of app_param with scope EXECUTION override the
 * defaults. The rows are cached and read again every 30 s, so a change made elsewhere (psql) applies within 30 s and
 * one made through the API at once. If the table can't be read (not created yet, database down) the last values
 * read stay in use, or the defaults.
 */
@Slf4j
@Service
public class AppParamService {

  public static final String SCOPE = "EXECUTION";

  private final AppParamRepository repository;
  private final Environment environment;
  @Lazy
  @Autowired
  private NotificationService notificationService;
  private volatile Map<ExecutionParam, AppParamEntity> overrides = new EnumMap<>(ExecutionParam.class);
  private final AtomicBoolean unreadableReported = new AtomicBoolean();
  /** Unknown keys and invalid values already warned about, so each is logged once, not every 30 s. */
  private final java.util.Set<String> reported = java.util.concurrent.ConcurrentHashMap.newKeySet();

  public AppParamService(AppParamRepository repository, Environment environment) {
    this.repository = repository;
    this.environment = environment;
    refresh();
  }

  /** Reads the rows again; unknown keys are logged and ignored, an invalid value falls back to the default. */
  @Scheduled(initialDelay = 30_000, fixedDelay = 30_000)
  public void refresh() {
    try {
      Map<ExecutionParam, AppParamEntity> read = new EnumMap<>(ExecutionParam.class);
      for (AppParamEntity row : repository.findByScope(SCOPE)) {
        ExecutionParam param = ExecutionParam.byKey(row.getParamKey()).orElse(null);
        if (param == null) {
          if (reported.add(row.getParamKey())) {
            log.warn("Parameters: unknown key '{}' in app_param ignored", row.getParamKey());
          }
          continue;
        }
        try {
          param.normalize(row.getParamValue());
          read.put(param, row);
        } catch (IllegalArgumentException e) {
          if (reported.add(param.key() + "=" + row.getParamValue())) {
            log.warn("Parameters: {} ignored, the default is used: {}", param.key(), e.getMessage());
          }
        }
      }
      logChanges(overrides, read);
      overrides = read;
      unreadableReported.set(false);
    } catch (DataAccessException e) {
      if (unreadableReported.compareAndSet(false, true)) {
        log.warn("Parameters: app_param could not be read ({}); keeping the values in use", e.getMessage());
      }
    }
  }

  private void logChanges(Map<ExecutionParam, AppParamEntity> before, Map<ExecutionParam, AppParamEntity> after) {
    for (ExecutionParam p : ExecutionParam.values()) {
      String was = before.containsKey(p) ? before.get(p).getParamValue() : null;
      String now = after.containsKey(p) ? after.get(p).getParamValue() : null;
      if (!java.util.Objects.equals(was, now)) {
        log.info("Parameters: {} = {}", p.key(), now != null ? p.normalize(now) : defaultOf(p) + " (default)");
      }
    }
  }

  /** The value in use: the row's, else the default. */
  public String value(ExecutionParam param) {
    AppParamEntity row = overrides.get(param);
    return row != null ? param.normalize(row.getParamValue()) : defaultOf(param);
  }

  public Duration duration(ExecutionParam param) {
    return DurationStyle.detectAndParse(value(param));
  }

  public boolean bool(ExecutionParam param) {
    return Boolean.parseBoolean(value(param));
  }

  public String string(ExecutionParam param) {
    return value(param);
  }

  /** Without a row: the old application property when it is set (and valid), else the built-in default. */
  String defaultOf(ExecutionParam param) {
    String legacy = environment.getProperty(param.legacyProperty());
    if (legacy != null && !legacy.isBlank()) {
      try {
        return param.normalize(param.fromLegacy(legacy));
      } catch (IllegalArgumentException e) {
        log.debug("Parameters: {} from {} ignored: {}", param.key(), param.legacyProperty(), e.getMessage());
      }
    }
    return param.defaultValue();
  }

  public List<AppParamDto> list() {
    return Arrays.stream(ExecutionParam.values()).map(this::dto).toList();
  }

  /** Sets {@code key} to {@code value} (checked first), or tells why not. */
  @Transactional
  public AppParamDto set(String key, String value, String user) {
    ExecutionParam param = find(key);
    String normalized = param.normalize(value);
    String was = value(param);
    AppParamEntity row = repository.findByScopeAndParamKey(SCOPE, param.key()).orElseGet(() -> {
      AppParamEntity created = new AppParamEntity();
      created.setScope(SCOPE);
      created.setParamKey(param.key());
      created.setDescription(param.description());
      return created;
    });
    row.setParamValue(normalized);
    row.setUpdatedBy(user);
    repository.save(row);
    refresh();
    announce(param, was, normalized, user);
    return dto(param);
  }

  /** Removes {@code key}'s row, so the default applies again. */
  @Transactional
  public AppParamDto reset(String key, String user) {
    ExecutionParam param = find(key);
    String was = value(param);
    repository.findByScopeAndParamKey(SCOPE, param.key()).ifPresent(repository::delete);
    refresh();
    announce(param, was, defaultOf(param) + " (default)", user);
    return dto(param);
  }

  private void announce(ExecutionParam param, String was, String now, String user) {
    log.info("Parameter {} changed by {}: {} -> {}", param.key(), user, was, now);
    if (notificationService != null && !was.equals(now)) {
      notificationService.notify("⚙️ Parameter " + param.key() + " changed by " + user + ": " + was + " → " + now);
    }
  }

  private ExecutionParam find(String key) {
    return ExecutionParam.byKey(key).orElseThrow(() ->
        new ResponseStatusException(HttpStatus.NOT_FOUND, "Parameter " + key + " not found"));
  }

  private AppParamDto dto(ExecutionParam param) {
    AppParamEntity row = overrides.get(param);
    return new AppParamDto(SCOPE, param.key(), value(param), defaultOf(param), row != null, param.kind().name(),
        param.min(), param.max(), param.description(), row != null ? row.getUpdatedBy() : null,
        row != null ? row.getUpdatedAt() : null);
  }
}
