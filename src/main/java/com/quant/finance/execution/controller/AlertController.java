package com.quant.finance.execution.controller;

import com.quant.finance.execution.config.ApplicationProperties;
import com.quant.finance.execution.dto.TVAlertDto;
import com.quant.finance.execution.dto.api.AlertDto;
import com.quant.finance.execution.dto.api.PageDto;
import com.quant.finance.execution.enums.AlertState;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.AlertService;
import com.quant.finance.execution.service.ManagementQueryService;
import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Slf4j
@RestController
@RequestMapping("/api/v1/alerts")
@RequiredArgsConstructor
public class AlertController {

  private final AlertService alertService;
  private final ManagementQueryService queryService;
  private final ApplicationProperties properties;

  @PostConstruct
  void warnIfWebhookOpen() {
    if (StringUtils.isBlank(properties.getSecurity().getWebhookSecret())) {
      log.warn("application.security.webhook-secret is not set: POST /api/v1/alerts/tv-hook accepts alerts from anyone");
    }
  }

  /**
   * TradingView's webhook. TradingView can't send headers, so the shared secret travels in the alert JSON
   * ("secret": "...") or as ?token=...; it is checked before anything is stored.
   */
  @PostMapping("/tv-hook")
  public ResponseEntity<Void> alert(@RequestBody TVAlertDto tvAlertDto,
                                    @RequestParam(name = "token", required = false) String token) {
    String expected = properties.getSecurity().getWebhookSecret();
    if (StringUtils.isNotBlank(expected)) {
      String given = StringUtils.defaultIfBlank(tvAlertDto.getSecret(), token);
      if (given == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
          given.getBytes(StandardCharsets.UTF_8))) {
        log.warn("Webhook alert refused: missing or wrong secret (ticker={}, strategy={})",
            tvAlertDto.getTicker(), tvAlertDto.getStrategy());
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
      }
    }
    tvAlertDto.setSecret(null);
    alertService.receiveAlert(tvAlertDto);
    return ResponseEntity.ok().build();
  }

  @GetMapping
  public PageDto<AlertDto> list(
      @RequestParam(required = false) AlertState state,
      @RequestParam(required = false) String symbol,
      @RequestParam(required = false) String strategy,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
      @PageableDefault(size = 50, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
    return queryService.alerts(state, symbol, strategy, from, to, pageable);
  }

  @GetMapping("/{id}")
  public AlertDto get(@PathVariable long id) {
    return queryService.alert(id);
  }

  /** Queues a FAILED or PROCESSED alert again; it is re-evaluated against today's strategies and positions. */
  @PostMapping("/{id}/retry")
  public AlertDto retry(@PathVariable long id) {
    return queryService.retryAlert(id, Roles.currentUsername());
  }
}
