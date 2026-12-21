package com.quant.finance.execution.service;

import com.quant.finance.execution.dto.api.StrategyDto;
import com.quant.finance.execution.dto.api.StrategyRequest;
import com.quant.finance.execution.dto.api.StrategyStatsDto;
import com.quant.finance.execution.entity.StrategyEntity;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import com.quant.finance.execution.enums.StrategyStatus;
import com.quant.finance.execution.repository.ExecutionRepository;
import com.quant.finance.execution.repository.OrderRepository;
import com.quant.finance.execution.repository.StrategyRepository;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Strategy CRUD for EngineUI. Strategies are matched to alerts and commands by exact name, so a name is unique for
 * ever (a deleted strategy keeps its name); deleting only marks it DELETED so its orders keep their history.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StrategyAdminService {

  private final StrategyRepository repository;
  private final OrderRepository orderRepository;
  private final ExecutionRepository executionRepository;
  private final NotificationService notificationService;

  @Transactional(readOnly = true)
  public List<StrategyDto> list(boolean includeDeleted) {
    return repository.findAll().stream()
        .filter(s -> includeDeleted || s.getStatus() != StrategyStatus.DELETED)
        .sorted(Comparator.comparing(StrategyEntity::getName, String.CASE_INSENSITIVE_ORDER))
        .map(StrategyDto::of)
        .toList();
  }

  @Transactional(readOnly = true)
  public StrategyDto get(int id) {
    return StrategyDto.of(find(id));
  }

  @Transactional
  public StrategyDto create(StrategyRequest request, String user) {
    String name = request.name().trim();
    if (repository.findByName(name).isPresent()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "A strategy named '" + name + "' already exists");
    }
    StrategyEntity strategy = new StrategyEntity();
    apply(strategy, request);
    strategy.setName(name);
    strategy.setStatus(StrategyStatus.ACTIVE);
    StrategyEntity saved = repository.save(strategy);
    log.info("Strategy '{}' (id={}) created by {}", saved.getName(), saved.getId(), user);
    notificationService.notify("Strategy '" + saved.getName() + "' created by " + user);
    return StrategyDto.of(saved);
  }

  @Transactional
  public StrategyDto update(int id, StrategyRequest request, String user) {
    StrategyEntity strategy = find(id);
    if (strategy.getStatus() == StrategyStatus.DELETED) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Strategy " + id + " is deleted");
    }
    String name = request.name().trim();
    if (!name.equals(strategy.getName())) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "A strategy can't be renamed: alerts and DecisionEngine find it by name. Create a new one instead.");
    }
    apply(strategy, request);
    log.info("Strategy '{}' (id={}) updated by {}", strategy.getName(), id, user);
    return StrategyDto.of(repository.save(strategy));
  }

  @Transactional
  public StrategyDto setStatus(int id, StrategyStatus status, String user) {
    StrategyEntity strategy = find(id);
    StrategyStatus previous = strategy.getStatus();
    strategy.setStatus(status);
    log.info("Strategy '{}' (id={}) {} -> {} by {}", strategy.getName(), id, previous, status, user);
    notificationService.notify("Strategy '" + strategy.getName() + "' " + previous + " -> " + status + " by " + user);
    return StrategyDto.of(repository.save(strategy));
  }

  @Transactional(readOnly = true)
  public List<StrategyStatsDto> stats() {
    Map<Integer, long[]> orders = new HashMap<>();
    for (Object[] row : orderRepository.countEntriesByStrategy()) {
      orders.put((Integer) row[0], new long[] {toLong(row[1]), toLong(row[2])});
    }
    Map<Integer, Object[]> fills = new HashMap<>();
    for (Object[] row : executionRepository.sumByStrategy()) {
      fills.put((Integer) row[0], row);
    }
    return repository.findAll().stream()
        .sorted(Comparator.comparing(StrategyEntity::getName, String.CASE_INSENSITIVE_ORDER))
        .map(s -> {
          long[] o = orders.getOrDefault(s.getId(), new long[] {0, 0});
          Object[] f = fills.get(s.getId());
          return new StrategyStatsDto(s.getId(), s.getName(), o[0], o[1],
              f != null ? toLong(f[1]) : 0,
              f != null ? toDecimal(f[2]) : BigDecimal.ZERO,
              f != null ? toDecimal(f[3]) : BigDecimal.ZERO);
        })
        .toList();
  }

  private StrategyEntity find(int id) {
    return repository.findById(id)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Strategy " + id + " not found"));
  }

  /**
   * Copies the request onto the strategy. The protective-order settings are checked first (400 with the reason), so a
   * strategy that can't protect its entries is never saved. Omitted modes mean FIXED.
   */
  private static void apply(StrategyEntity strategy, StrategyRequest request) {
    StopMode stopMode = request.stopMode() != null ? request.stopMode() : StopMode.FIXED;
    TakeProfitMode takeProfitMode = request.takeProfitMode() != null ? request.takeProfitMode() : TakeProfitMode.FIXED;
    ProtectiveOrders.problem(new ProtectiveOrders.Settings(stopMode, request.stopLossPercentage(),
            request.trailingStopPercentage(), request.trailActivationPercentage(), takeProfitMode,
            request.takeProfitPercentage(), request.lockInTrailingPercentage()))
        .ifPresent(reason -> {
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
        });
    strategy.setStopMode(stopMode);
    strategy.setTrailingStopPercentage(request.trailingStopPercentage());
    strategy.setTrailActivationPercentage(request.trailActivationPercentage());
    strategy.setTakeProfitMode(takeProfitMode);
    strategy.setLockInTrailingPercentage(request.lockInTrailingPercentage());
    strategy.setType(request.type());
    strategy.setPositionType(request.positionType());
    strategy.setBuyOrderType(request.buyOrderType());
    strategy.setBuyLimitCeiling(request.buyLimitCeiling());
    strategy.setSellOrderType(request.sellOrderType());
    strategy.setSellLimitFloor(request.sellLimitFloor());
    strategy.setMaxPositionAmount(request.maxPositionAmount());
    strategy.setTakeProfitPercentage(request.takeProfitPercentage());
    strategy.setStopLossPercentage(request.stopLossPercentage());
    strategy.setDescription(request.description());
  }

  private static long toLong(Object value) {
    return value == null ? 0 : ((Number) value).longValue();
  }

  private static BigDecimal toDecimal(Object value) {
    if (value == null) {
      return BigDecimal.ZERO;
    }
    return value instanceof BigDecimal decimal ? decimal : new BigDecimal(value.toString());
  }
}
