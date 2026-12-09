package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.StrategyDto;
import com.quant.finance.execution.dto.api.StrategyRequest;
import com.quant.finance.execution.dto.api.StrategyStatsDto;
import com.quant.finance.execution.enums.StrategyStatus;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.StrategyAdminService;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reading is open to every user; changes need ADMIN (SecurityConfig). */
@RestController
@RequestMapping("/api/v1/strategies")
@RequiredArgsConstructor
public class StrategyController {

  /** Body of the status change. */
  public record StatusRequest(StrategyStatus status) {
  }

  private final StrategyAdminService service;

  @GetMapping
  public List<StrategyDto> list(@RequestParam(defaultValue = "false") boolean includeDeleted) {
    return service.list(includeDeleted);
  }

  @GetMapping("/stats")
  public List<StrategyStatsDto> stats() {
    return service.stats();
  }

  @GetMapping("/{id}")
  public StrategyDto get(@PathVariable int id) {
    return service.get(id);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public StrategyDto create(@Valid @RequestBody StrategyRequest request) {
    return service.create(request, Roles.currentUsername());
  }

  @PutMapping("/{id}")
  public StrategyDto update(@PathVariable int id, @Valid @RequestBody StrategyRequest request) {
    return service.update(id, request, Roles.currentUsername());
  }

  /** ACTIVE trades; STOPPED may only close positions; DELETED does nothing (and is hidden by default). */
  @PostMapping("/{id}/status")
  public StrategyDto setStatus(@PathVariable int id, @RequestBody StatusRequest request) {
    if (request.status() == null) {
      throw new IllegalArgumentException("status is required");
    }
    return service.setStatus(id, request.status(), Roles.currentUsername());
  }

  @DeleteMapping("/{id}")
  public StrategyDto delete(@PathVariable int id) {
    return service.setStatus(id, StrategyStatus.DELETED, Roles.currentUsername());
  }
}
