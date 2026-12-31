package com.quant.finance.execution.service;

import com.ib.client.Types;
import com.quant.finance.execution.dto.TVAlertDto;
import com.quant.finance.execution.entity.AlertEntity;
import com.quant.finance.execution.enums.AlertState;
import com.quant.finance.execution.mapper.AlertMapper;
import com.quant.finance.execution.repository.AlertRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class AlertService {
  private final AlertRepository repository;
  private final AlertMapper alertMapper;
  private final StrategyService strategyService;
  private final NotificationService notificationService;
  private final AppParamService params;
  private final AlertRouter alertRouter;

  public AlertService(AlertRepository repository,
                      AlertMapper alertMapper,
                      NotificationService notificationService,
                      @Lazy StrategyService strategyService,
                      AppParamService params,
                      AlertRouter alertRouter) {
    this.repository = repository;
    this.alertMapper = alertMapper;
    this.notificationService = notificationService;
    this.strategyService = strategyService;
    this.params = params;
    this.alertRouter = alertRouter;
  }

  @Async
  @Transactional
  public void receiveAlert(TVAlertDto tvAlertDto) {
    AlertEntity alert = alertMapper.toEntity(tvAlertDto);
    alert.setState(AlertState.RECEIVED);

    try {
      log.info("Received alert: {}", tvAlertDto);
      alertRouter.routeToPartner(tvAlertDto);
      notificationService.notify(tvAlertDto);
      alert = repository.save(alert);
    } catch (Exception e) {
      log.error(e.getMessage(), e);
      updateStateAndDescription(alert, AlertState.FAILED, e.getMessage());
      notificationService.notify(e.getMessage());
    }
  }

  @Transactional
  public void processAlert(AlertEntity alert) {
    log.info("Processing alert: {}", alert);
    updateState(alert, AlertState.IN_PROCESS);

    if (alert.getPeerSymbol() == null || alert.getPeerSymbol().isBlank()) {
      try {
        strategyService.executeStrategy(alert);
      } catch (Exception e) {
        log.error(e.getMessage(), e);
        updateStateAndDescription(alert, AlertState.FAILED, e.getMessage());
        notificationService.notify(
            "Error while alert processing: " + e.getMessage());
      }

      return;
    }

    if (alert.getAction() == Types.Action.BUY) {
      try {
        AlertEntity peerAlert = alert.duplicateForPeerTickerProcessing();
        strategyService.executeStrategy(peerAlert);
        Thread.sleep(params.duration(com.quant.finance.execution.config.ExecutionParam.ALERTS_PAIR_LEG_PAUSE).toMillis());
        strategyService.executeStrategy(alert);
      } catch (Exception e) {
        log.error(e.getMessage(), e);
        updateStateAndDescription(alert, AlertState.FAILED, e.getMessage());
        notificationService.notify(
            "Error while alert processing: " + e.getMessage());
      }
    } else {
      try {
        strategyService.executeStrategy(alert);
        Thread.sleep(params.duration(com.quant.finance.execution.config.ExecutionParam.ALERTS_PAIR_LEG_PAUSE).toMillis());
        AlertEntity peerAlert = alert.duplicateForPeerTickerProcessing();
        strategyService.executeStrategy(peerAlert);
      } catch (Exception e) {
        log.error(e.getMessage(), e);
        updateStateAndDescription(alert, AlertState.FAILED, e.getMessage());
        notificationService.notify(
            "Error while alert processing: " + e.getMessage());
      }
    }

  }

  @Transactional
  public AlertEntity save(TVAlertDto tvAlertDto) {
    return repository.save(alertMapper.toEntity(tvAlertDto));
  }

  @Transactional
  public AlertEntity updateState(AlertEntity alert, AlertState alertState) {
    alert.setState(alertState);
    return repository.save(alert);
  }

  @Transactional
  public AlertEntity updateStateAndDescription(AlertEntity alert, AlertState alertState,
                                               String description) {
    alert.setState(alertState);
    alert.setDescription(description);
    return repository.save(alert);
  }
}
