package com.quant.finance.execution.service;

import com.quant.finance.execution.client.IBClient;
import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.marketdata.LiveBarFeed;
import com.quant.finance.execution.dto.api.EngineStatusDto;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

/** Builds the engine status: IB connection, uptime, open positions and whether a kill switch blocks trading. */
@Service
@RequiredArgsConstructor
public class EngineStatusService {

  private final ApplicationProperties properties;
  private final EngineService engineService;
  private final PositionService positionService;
  private final KillSwitchGuard killSwitchGuard;
  private final LiveBarFeed liveBarFeed;
  @Lazy
  @Autowired
  private IBClient ibClient;

  public EngineStatusDto status(String user, List<String> roles) {
    ApplicationProperties.Client.Gateway gateway = properties.getClient().getGateway();
    List<String> blocking = killSwitchGuard.blockingNow().stream().map(KillSwitchGuard::describe).toList();
    Instant startedAt = engineService.getStartedAt();
    return new EngineStatusDto(isConnected(), gateway.getHost(), gateway.getPort(), gateway.getId(),
        properties.getAccount().getId(), startedAt, Duration.between(startedAt, Instant.now()).toSeconds(),
        engineService.getServiceName(), positionService.getAll().size(), !blocking.isEmpty(), blocking, user, roles,
        liveBarFeed.openStreams(), liveBarFeed.maxStreams());
  }

  private boolean isConnected() {
    try {
      return ibClient.getEClientSocket() != null && ibClient.isConnected();
    } catch (Exception e) {
      return false;
    }
  }
}
