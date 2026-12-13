package com.quant.finance.execution.service;

import com.ib.client.OrderStatus;
import com.quant.finance.execution.dto.api.AlertDto;
import com.quant.finance.execution.dto.api.ExecutionDto;
import com.quant.finance.execution.dto.api.OrderDto;
import com.quant.finance.execution.dto.api.PageDto;
import com.quant.finance.execution.entity.AlertEntity;
import com.quant.finance.execution.entity.ExecutionEntity;
import com.quant.finance.execution.entity.OrderEntity;
import com.quant.finance.execution.enums.AlertState;
import com.quant.finance.execution.repository.AlertRepository;
import com.quant.finance.execution.repository.ExecutionRepository;
import com.quant.finance.execution.repository.OrderRepository;
import jakarta.persistence.criteria.JoinType;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The filtered, paged lists behind EngineUI's Orders, Executions and Alerts screens. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ManagementQueryService {

  /** Filters for the order list; null fields don't filter. */
  public record OrderFilter(OrderStatus status, String symbol, Integer strategyId, String createdBy,
                            LocalDateTime from, LocalDateTime to, boolean entriesOnly) {
  }

  private final OrderRepository orderRepository;
  private final ExecutionRepository executionRepository;
  private final AlertRepository alertRepository;

  @Transactional(readOnly = true)
  public PageDto<OrderDto> orders(OrderFilter filter, Pageable pageable) {
    Specification<OrderEntity> spec = Specification.unrestricted();
    if (filter.status() != null) {
      spec = spec.and((r, q, cb) -> cb.equal(r.get("status"), filter.status()));
    }
    if (StringUtils.isNotBlank(filter.symbol())) {
      spec = spec.and((r, q, cb) -> cb.equal(cb.upper(r.get("symbol")), filter.symbol().trim().toUpperCase(Locale.ROOT)));
    }
    if (filter.strategyId() != null) {
      spec = spec.and((r, q, cb) -> cb.equal(r.join("strategy", JoinType.LEFT).get("id"), filter.strategyId()));
    }
    if (StringUtils.isNotBlank(filter.createdBy())) {
      spec = spec.and((r, q, cb) -> cb.equal(r.get("createdBy"), filter.createdBy().trim()));
    }
    if (filter.from() != null) {
      spec = spec.and((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("createdAt"), filter.from()));
    }
    if (filter.to() != null) {
      spec = spec.and((r, q, cb) -> cb.lessThan(r.get("createdAt"), filter.to()));
    }
    if (filter.entriesOnly()) {
      spec = spec.and((r, q, cb) -> cb.isNull(r.get("parentOrderId")));
    }
    return PageDto.of(orderRepository.findAll(spec, pageable), OrderDto::of);
  }

  @Transactional(readOnly = true)
  public OrderDto order(int id) {
    return orderRepository.findById(id).map(OrderDto::of)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order " + id + " not found"));
  }

  @Transactional(readOnly = true)
  public PageDto<ExecutionDto> executions(String symbol, Integer strategyId, LocalDateTime from, LocalDateTime to,
                                          Pageable pageable) {
    Specification<ExecutionEntity> spec = Specification.unrestricted();
    if (StringUtils.isNotBlank(symbol)) {
      spec = spec.and((r, q, cb) -> cb.equal(cb.upper(r.get("order").get("symbol")), symbol.trim().toUpperCase(Locale.ROOT)));
    }
    if (strategyId != null) {
      spec = spec.and((r, q, cb) ->
          cb.equal(r.join("order").join("strategy", JoinType.LEFT).get("id"), strategyId));
    }
    if (from != null) {
      spec = spec.and((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("createdAt"), from));
    }
    if (to != null) {
      spec = spec.and((r, q, cb) -> cb.lessThan(r.get("createdAt"), to));
    }
    return PageDto.of(executionRepository.findAll(spec, pageable), ExecutionDto::of);
  }

  @Transactional(readOnly = true)
  public PageDto<AlertDto> alerts(AlertState state, String symbol, String strategy, LocalDateTime from,
                                  LocalDateTime to, Pageable pageable) {
    Specification<AlertEntity> spec = Specification.unrestricted();
    if (state != null) {
      spec = spec.and((r, q, cb) -> cb.equal(r.get("state"), state));
    }
    if (StringUtils.isNotBlank(symbol)) {
      spec = spec.and((r, q, cb) -> cb.equal(cb.upper(r.get("symbol")), symbol.trim().toUpperCase(Locale.ROOT)));
    }
    if (StringUtils.isNotBlank(strategy)) {
      spec = spec.and((r, q, cb) -> cb.equal(r.get("strategy"), strategy.trim()));
    }
    if (from != null) {
      spec = spec.and((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("createdAt"), from));
    }
    if (to != null) {
      spec = spec.and((r, q, cb) -> cb.lessThan(r.get("createdAt"), to));
    }
    return PageDto.of(alertRepository.findAll(spec, pageable), AlertDto::of);
  }

  @Transactional(readOnly = true)
  public AlertDto alert(long id) {
    return AlertDto.of(findAlert(id));
  }

  /**
   * Puts a finished alert back in the queue; the alert scheduler processes it again within a second, with today's
   * positions, strategies and kill switches. Alerts still waiting or being processed can't be retried.
   */
  @Transactional
  public AlertDto retryAlert(long id, String user) {
    AlertEntity alert = findAlert(id);
    if (alert.getState() != AlertState.FAILED && alert.getState() != AlertState.PROCESSED) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Alert " + id + " is " + alert.getState() + "; only FAILED or PROCESSED alerts can be retried");
    }
    String previous = alert.getState() + (alert.getDescription() != null ? ": " + alert.getDescription() : "");
    alert.setState(AlertState.RECEIVED);
    alert.setDescription(StringUtils.abbreviate("Retried by " + user + " at "
        + LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME) + " (was " + previous + ")", 2000));
    log.info("Alert {} queued again by {} (was {})", id, user, previous);
    return AlertDto.of(alertRepository.save(alert));
  }

  private AlertEntity findAlert(long id) {
    return alertRepository.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Alert " + id + " not found"));
  }
}
