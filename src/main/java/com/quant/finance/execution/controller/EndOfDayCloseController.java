package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.EndOfDayCloseDto;
import com.quant.finance.execution.dto.api.EndOfDayCloseRequest;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.EndOfDayCloseService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The end-of-day close: every stock position is closed minutesBeforeClose before IB's regular close on the days it is
 * on, and no entry opens after that until the next trading day. Reading is open to every user; changing it needs ADMIN
 * (SecurityConfig).
 */
@RestController
@RequestMapping("/api/v1/end-of-day-close")
@RequiredArgsConstructor
public class EndOfDayCloseController {

  private final EndOfDayCloseService service;

  @GetMapping
  public EndOfDayCloseDto get() {
    return service.get();
  }

  @PutMapping
  public EndOfDayCloseDto update(@Valid @RequestBody EndOfDayCloseRequest request) {
    return service.update(request, Roles.currentUsername());
  }
}
