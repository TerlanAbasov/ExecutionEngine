package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.AppParamDto;
import com.quant.finance.execution.dto.api.AppParamRequest;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.AppParamService;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ExecutionEngine's runtime parameters (app_param, scope EXECUTION): every known key with the value in use, its
 * default and whether a row overrides it. Each change applies without a restart. Reading is open to every user;
 * changes need ADMIN (SecurityConfig).
 */
@RestController
@RequestMapping("/api/v1/params")
@RequiredArgsConstructor
public class AppParamController {

  private final AppParamService service;

  @GetMapping
  public List<AppParamDto> list() {
    return service.list();
  }

  /** Sets the parameter; 400 with the reason when the value isn't valid for it. */
  @PutMapping("/{key}")
  public AppParamDto update(@PathVariable String key, @Valid @RequestBody AppParamRequest request) {
    return service.set(key, request.value(), Roles.currentUsername());
  }

  /** Removes the override, so the default applies again. */
  @PostMapping("/{key}/reset")
  public AppParamDto reset(@PathVariable String key) {
    return service.reset(key, Roles.currentUsername());
  }
}
