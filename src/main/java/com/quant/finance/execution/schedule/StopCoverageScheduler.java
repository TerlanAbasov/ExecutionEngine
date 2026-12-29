package com.quant.finance.execution.schedule;

import com.quant.finance.execution.service.ProtectionGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the stop check: first 30 s after startup (positions and open orders are known by then), then every minute.
 */
@Component
@RequiredArgsConstructor
public class StopCoverageScheduler {

  private final ProtectionGuard protectionGuard;

  @Scheduled(initialDelayString = "${application.params.stopCheckInitialDelay:30000}",
      fixedDelayString = "${application.params.stopCheckDelay:60000}")
  public void checkStops() {
    protectionGuard.checkStopCoverage();
  }
}
