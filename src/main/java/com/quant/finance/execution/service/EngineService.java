package com.quant.finance.execution.service;

import com.quant.finance.execution.config.ApplicationProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
 * process, so the caller is answered before systemctl runs. A deploy is watched until it ends; if it fails, Telegram is
 * told, with the end of its log (readable when the service user is in the systemd-journal group).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EngineService {

  private static final Duration DEPLOY_POLL = Duration.ofSeconds(5);
  private static final Duration DEPLOY_TIMEOUT = Duration.ofMinutes(40);
  private static final int LOG_LINES = 15;
  private static final int LOG_MAX_CHARS = 3000;

  private final ApplicationProperties properties;
  private final NotificationService notificationService;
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
    background("restart", () -> systemctl("restart", getServiceName()));
  }

  public void stopEngine() {
    background("stop", () -> systemctl("stop", getServiceName()));
  }

  public void startEngine() {
    background("start", () -> systemctl("start", getServiceName()));
  }

  /**
   * Starts the deploy unit without waiting for it (--no-block): deploy.sh pulls main, builds and restarts this app,
   * so it must not run inside this process. Then watches the unit: a successful deploy with changes restarts this
   * app (ending the watch); a failure is sent to Telegram. Its output is in journalctl -u &lt;deploy unit&gt;.
   */
  public void deployEngine() {
    String unit = getDeployServiceName();
    background("deploy", () -> deploy(unit));
  }

  private void deploy(String unit) throws IOException, InterruptedException {
    String before = show(unit, "InvocationID");
    Exec start = systemctl("start", "--no-block", unit);
    if (start.exitCode() != 0) {
      notifyDeployFailed(unit, "could not be started (exit code " + start.exitCode()
          + "). Check the sudoers rule for start --no-block " + unit + ".", start.output());
      return;
    }
    Instant deadline = Instant.now().plus(DEPLOY_TIMEOUT);
    while (Instant.now().isBefore(deadline)) {
      Thread.sleep(DEPLOY_POLL.toMillis());
      String invocation = show(unit, "InvocationID");
      String state = show(unit, "ActiveState");
      if (invocation.isEmpty() || invocation.equals(before) || "activating".equals(state) || "active".equals(state)) {
        continue; // not started yet, or still running
      }
      String result = show(unit, "Result");
      if ("success".equals(result)) {
        log.info("✅ {} finished without restarting this app: no new changes on main", unit);
      } else {
        notifyDeployFailed(unit, "failed (" + result + "). The running version was not replaced.",
            journalTail(invocation));
      }
      return;
    }
    notifyDeployFailed(unit, "is still running after " + DEPLOY_TIMEOUT.toMinutes() + " minutes.",
        journalTail(show(unit, "InvocationID")));
  }

  private void notifyDeployFailed(String unit, String what, String logTail) {
    log.error("❌ Deploy {} {}\n{}", unit, what, logTail);
    // legacy Markdown: nothing inside ``` is parsed, but a backtick in the log would end the block
    String logBlock = logTail.isBlank() ? "" : "\n```\n" + logTail.replace('`', '\'') + "\n```";
    notificationService.notify("❌ *Deploy failed*: " + unit + " " + what + logBlock
        + "\nFull log: journalctl -u " + unit);
  }

  /** The end of one run's log; a hint instead when the service user may not read the journal. */
  private String journalTail(String invocation) {
    if (invocation.isEmpty()) {
      return "";
    }
    try {
      Exec journal = exec(List.of("journalctl", "_SYSTEMD_INVOCATION_ID=" + invocation, "-o", "cat",
          "-n", String.valueOf(LOG_LINES), "--no-pager"));
      String text = journal.output();
      if (journal.exitCode() != 0 || text.isBlank() || text.contains("insufficient permissions")) {
        return "(log not readable here: add the service user to the systemd-journal group)";
      }
      return text.length() > LOG_MAX_CHARS ? "…" + text.substring(text.length() - LOG_MAX_CHARS) : text;
    } catch (IOException e) {
      return "(could not read the log: " + e.getMessage() + ")";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "";
    }
  }

  /** One property of a unit ({@code systemctl show}); needs no sudo. Empty when it cannot be read. */
  private String show(String unit, String property) throws IOException, InterruptedException {
    Exec result = exec(List.of("/usr/bin/systemctl", "show", "-p", property, "--value", unit));
    return result.exitCode() == 0 ? result.output() : "";
  }

  /** Runs {@code sudo -n systemctl <args>} (-n: never prompt for a password) and logs what it printed. */
  private Exec systemctl(String... args) throws IOException, InterruptedException {
    String action = String.join(" ", args);
    List<String> command = new ArrayList<>(List.of("sudo", "-n", "/usr/bin/systemctl"));
    command.addAll(List.of(args));
    Exec result = exec(command);
    result.output().lines().forEach(line -> log.info("[SYSTEMCTL] {}", line));
    if (result.exitCode() == 0) {
      log.info("✅ systemctl {} succeeded", action);
    } else {
      log.error("❌ systemctl {} failed. Exit code: {}", action, result.exitCode());
    }
    return result;
  }

  private static Exec exec(List<String> command) throws IOException, InterruptedException {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output;
    try (InputStream in = process.getInputStream()) {
      output = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
    }
    return new Exec(process.waitFor(), output);
  }

  private record Exec(int exitCode, String output) {}

  private interface Task {
    void run() throws IOException, InterruptedException;
  }

  /**
   * Runs {@code task} on its own thread with the caller's log context, one second later so the HTTP/Telegram reply
   * goes out before systemd stops this process.
   */
  private void background(String name, Task task) {
    Map<String, String> logContext = MDC.getCopyOfContextMap();
    Thread worker = new Thread(() -> {
      if (logContext != null) {
        MDC.setContextMap(logContext);
      }
      try {
        Thread.sleep(1000);
        task.run();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (IOException e) {
        log.error("systemctl {} could not run", name, e);
        if ("deploy".equals(name)) {
          notifyDeployFailed(getDeployServiceName(), "could not be started: " + e.getMessage(), "");
        }
      }
    }, "systemctl-" + name);
    worker.setDaemon(false);
    worker.start();
  }
}
