package com.quant.finance.execution.service;

import com.quant.finance.execution.config.ApplicationProperties;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Restarts, stops and starts this app's systemd unit (application.engine.service-name, default execution-engine),
 * and deploys by starting the oneshot unit application.engine.deploy-service-name (default deploy-execution-engine), which
 * runs deploy.sh outside this process. Needs a passwordless sudoers rule for the service user (app on the VPS), in
 * /etc/sudoers.d/execution-engine:
 * {@code app ALL=(root) NOPASSWD: /usr/bin/systemctl restart execution-engine,
 * /usr/bin/systemctl stop execution-engine, /usr/bin/systemctl start execution-engine,
 * /usr/bin/systemctl start --no-block deploy-execution-engine}. Each call runs in the background: restart and stop end this
 * process, so the caller is answered before systemctl runs.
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

  public String getDeployServiceName() {
    return properties.getEngine().getDeployServiceName();
  }

  public void restartEngine() {
    systemctl("restart", getServiceName());
  }

  public void stopEngine() {
    systemctl("stop", getServiceName());
  }

  public void startEngine() {
    systemctl("start", getServiceName());
  }

  /**
   * Starts the deploy unit without waiting for it (--no-block): deploy.sh pulls main, builds and restarts this app,
   * so it must not run inside this process. Its output is in journalctl -u &lt;deploy unit&gt;.
   */
  public void deployEngine() {
    systemctl("start", "--no-block", getDeployServiceName());
  }

  /** Runs {@code sudo -n systemctl <args>} on a background thread; the last argument is the unit. */
  private void systemctl(String... args) {
    String action = String.join(" ", args);
    Map<String, String> logContext = MDC.getCopyOfContextMap();
    Thread worker = new Thread(() -> {
      if (logContext != null) {
        MDC.setContextMap(logContext);
      }
      run(action, args);
    }, "systemctl-" + args[0]);
    worker.setDaemon(false);
    worker.start();
  }

  private void run(String action, String... args) {
    try {
      // give the HTTP/Telegram reply a moment to go out before systemd stops this process
      Thread.sleep(1000);
      // -n: never prompt for a password; fail at once if the sudoers rule is missing
      List<String> command = new ArrayList<>(List.of("sudo", "-n", "/usr/bin/systemctl"));
      command.addAll(List.of(args));
      ProcessBuilder pb = new ProcessBuilder(command);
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
        log.info("✅ systemctl {} succeeded", action);
      } else {
        log.error("❌ systemctl {} failed. Exit code: {}", action, exitCode);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (IOException e) {
      log.error("systemctl {} could not run", action, e);
    }
  }
}
