package com.quant.finance.execution.schedule;

import com.quant.finance.execution.service.OpenOrderReconciler;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * First 30 s after startup (positions are known by then), then every minute: asks IB for its open orders; when the
 * list ends, the order table is reconciled with it and the stop check runs (see OpenOrderReconciler).
 */
@Component
@RequiredArgsConstructor
public class StopCoverageScheduler {

  private final OpenOrderReconciler openOrderReconciler;

  @Scheduled(initialDelayString = "${application.params.stopCheckInitialDelay:30000}",
      fixedDelayString = "${application.params.stopCheckDelay:60000}")
  public void checkStops() {
    openOrderReconciler.refresh();
  }
}
