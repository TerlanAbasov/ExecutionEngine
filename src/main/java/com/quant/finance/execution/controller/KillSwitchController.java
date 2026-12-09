package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.KillSwitchDto;
import com.quant.finance.execution.dto.api.KillSwitchRequest;
import com.quant.finance.execution.enums.KillSwitchAction;
import com.quant.finance.execution.enums.KillSwitchReason;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.KillSwitchService;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Reading is open to every user; everything else needs ADMIN (SecurityConfig). */
@RestController
@RequestMapping("/api/v1/kill-switches")
@RequiredArgsConstructor
public class KillSwitchController {

  /** Body for activating: an optional note, and for stop-all an optional action override. */
  public record ActivateRequest(String detail, KillSwitchAction triggerAction) {
  }

  private final KillSwitchService service;

  @GetMapping
  public List<KillSwitchDto> list() {
    return service.list();
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public KillSwitchDto create(@Valid @RequestBody KillSwitchRequest request) {
    return service.create(request, Roles.currentUsername());
  }

  @PutMapping("/{id}")
  public KillSwitchDto update(@PathVariable int id, @Valid @RequestBody KillSwitchRequest request) {
    return service.update(id, request, Roles.currentUsername());
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable int id) {
    service.delete(id, Roles.currentUsername());
  }

  @PostMapping("/{id}/activate")
  public KillSwitchService.ActivationResult activate(@PathVariable int id,
                                                     @RequestBody(required = false) ActivateRequest request) {
    return service.activate(id, KillSwitchReason.MANUAL, request != null ? request.detail() : null,
        Roles.currentUsername());
  }

  @PostMapping("/{id}/deactivate")
  public KillSwitchDto deactivate(@PathVariable int id) {
    return service.deactivate(id, Roles.currentUsername());
  }

  /** The big red button: activates the GLOBAL switch (created if missing). */
  @PostMapping("/stop-all")
  public KillSwitchService.ActivationResult stopAll(@RequestBody(required = false) ActivateRequest request) {
    return service.stopAllTrading(request != null ? request.detail() : null,
        request != null ? request.triggerAction() : null, Roles.currentUsername());
  }
}
