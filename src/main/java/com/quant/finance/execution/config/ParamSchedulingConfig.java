package com.quant.finance.execution.config;

import com.quant.finance.execution.schedule.AlertScheduler;
import com.quant.finance.execution.schedule.ConnectionScheduler;
import com.quant.finance.execution.schedule.KillSwitchMonitor;
import com.quant.finance.execution.schedule.PositionScheduler;
import com.quant.finance.execution.schedule.StopCoverageScheduler;
import com.quant.finance.execution.service.AppParamService;
import com.quant.finance.execution.service.EndOfDayCloseService;
import com.quant.finance.execution.service.StopTrailer;
import com.quant.finance.execution.service.StreamService;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.TriggerContext;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * The engine's periodic jobs, each run again its interval parameter after the last run ended (a fixed delay, as
 * {@code @Scheduled} did). The interval is read again every second, so a change in app_param applies within a
 * second (and within 30 s when made in the table directly, see {@link AppParamService}). The first delays are fixed:
 * they only matter once, at startup.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class ParamSchedulingConfig implements SchedulingConfigurer {

  private final AppParamService params;
  private final ObjectProvider<ObservationRegistry> observations;
  private final AlertScheduler alerts;
  private final ConnectionScheduler connection;
  private final PositionScheduler positions;
  private final KillSwitchMonitor killSwitches;
  private final StopCoverageScheduler stopCoverage;
  private final StopTrailer stopTrailer;
  private final StreamService streams;
  private final EndOfDayCloseService endOfDayClose;

  @Override
  public void configureTasks(ScheduledTaskRegistrar registrar) {
    add(registrar, "alerts", alerts::processAlerts, Duration.ZERO, ExecutionParam.ALERTS_PROCESS_INTERVAL);
    add(registrar, "ib-connection", connection::checkConnectivity, Duration.ZERO,
        ExecutionParam.IB_CONNECTION_CHECK_INTERVAL);
    add(registrar, "positions", positions::syncronizePositions, Duration.ZERO, ExecutionParam.POSITIONS_SYNC_INTERVAL);
    add(registrar, "kill-switches", killSwitches::checkLimits, Duration.ZERO,
        ExecutionParam.KILL_SWITCH_CHECK_INTERVAL);
    add(registrar, "stop-coverage", stopCoverage::checkStops, Duration.ofSeconds(30),
        ExecutionParam.PROTECTION_CHECK_INTERVAL);
    add(registrar, "stop-trailer", stopTrailer::scheduled, Duration.ofSeconds(45),
        ExecutionParam.STOP_TRAILER_CHECK_INTERVAL);
    add(registrar, "stream-snapshot", streams::broadcastSnapshot, Duration.ZERO,
        ExecutionParam.MARKET_DATA_SNAPSHOT_INTERVAL);
    add(registrar, "end-of-day-close", endOfDayClose::scheduled, Duration.ofSeconds(60),
        ExecutionParam.END_OF_DAY_CLOSE_CHECK_INTERVAL);
  }

  private void add(ScheduledTaskRegistrar registrar, String name, Runnable job, Duration firstDelay,
                   ExecutionParam interval) {
    ObservationRegistry registry = observations.getIfAvailable(() -> ObservationRegistry.NOOP);
    Runnable observed = () -> {
      try {
        Observation.createNotStarted("tasks.scheduled.execution", registry)
            .lowCardinalityKeyValue("code.function", name)
            .observe(job);
      } catch (RuntimeException e) {
        log.error("Scheduled job {} failed", name, e);
      }
    };
    ParamJob paramJob = new ParamJob(observed, firstDelay, () -> params.duration(interval), Clock.systemUTC());
    registrar.addTriggerTask(paramJob, paramJob);
  }

  /**
   * A job run {@code interval} after its last run ended (a fixed delay), the interval read again at every wake-up:
   * it wakes at the latest every {@link #RECHECK}, so a shorter interval set in app_param applies within a second,
   * not after the longer wait already started. A wake-up before the job is due does nothing.
   */
  static final class ParamJob implements Runnable, Trigger {

    static final Duration RECHECK = Duration.ofSeconds(1);

    private final Runnable job;
    private final Supplier<Duration> interval;
    private final Clock clock;
    private final Instant firstDue;
    private volatile Instant lastEnd;

    ParamJob(Runnable job, Duration firstDelay, Supplier<Duration> interval, Clock clock) {
      this.job = job;
      this.interval = interval;
      this.clock = clock;
      this.firstDue = clock.instant().plus(firstDelay);
    }

    Instant due() {
      return lastEnd == null ? firstDue : lastEnd.plus(interval.get());
    }

    @Override
    public void run() {
      if (clock.instant().isBefore(due())) {
        return;
      }
      try {
        job.run();
      } finally {
        lastEnd = clock.instant();
      }
    }

    @Override
    public Instant nextExecution(TriggerContext context) {
      Instant now = clock.instant();
      Instant due = due();
      Instant recheck = now.plus(RECHECK);
      return due.isBefore(now) ? now : due.isBefore(recheck) ? due : recheck;
    }
  }
}
