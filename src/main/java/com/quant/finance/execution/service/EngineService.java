package com.quant.finance.execution.service;

import com.quant.finance.execution.config.ApplicationProperties;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.time.Instant;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Restarts, stops and starts this app's systemd unit (application.engine.service-name, default execution-engine).
 * Needs a passwordless sudoers rule for the service user (app on the VPS), in /etc/sudoers.d/execution-engine:
 * {@code app ALL=(root) NOPASSWD: /usr/bin/systemctl restart execution-engine,
 * /usr/bin/systemctl stop execution-engine, /usr/bin/systemctl start execution-engine}. Each call runs in the
 * background: restart and stop end this process, so the caller is answered before systemctl runs.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EngineService {

  private final ApplicationProperties properties;
  private final Instant startedAt = Instant.now();

  public Instant getStartedAt() {
    return startedAt;
  }

  public String getServiceName() {
    return properties.getEngine().getServiceName();
  }

  public void restartEngine() {
    systemctl("restart");
  }

  public void stopEngine() {
    systemctl("stop");
  }

  public void startEngine() {
    systemctl("start");
  }

  private void systemctl(String action) {
    String unit = getServiceName();
    Map<String, String> logContext = MDC.getCopyOfContextMap();
    Thread worker = new Thread(() -> {
      if (logContext != null) {
        MDC.setContextMap(logContext);
      }
      run(action, unit);
    }, "systemctl-" + action);
    worker.setDaemon(false);
    worker.start();
  }

  private void run(String action, String unit) {
    try {
      // give the HTTP/Telegram reply a moment to go out before systemd stops this process
      Thread.sleep(1000);
      // -n: never prompt for a password; fail at once if the sudoers rule is missing
      ProcessBuilder pb = new ProcessBuilder("sudo", "-n", "/usr/bin/systemctl", action, unit);
      pb.redirectErrorStream(true);
      Process process = pb.start();
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          log.info("[SYSTEMCTL] {}", line);
        }
      }
      int exitCode = process.waitFor();
      if (exitCode == 0) {
        log.info("✅ systemctl {} {} succeeded", action, unit);
      } else {
        log.error("❌ systemctl {} {} failed. Exit code: {}", action, unit, exitCode);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (IOException e) {
      log.error("systemctl {} {} could not run", action, unit, e);
    }
  }
}
