package com.quant.finance.execution.controller;

import com.quant.finance.execution.dto.api.EngineStatusDto;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.EngineService;
import com.quant.finance.execution.service.EngineStatusService;
import com.quant.finance.execution.service.StreamService;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class EngineController {

  private final EngineStatusService engineStatusService;
  private final EngineService engineService;
  private final StreamService streamService;

  /** Connection, uptime, open positions, whether a kill switch blocks trading, and who is asking. */
  @GetMapping("/engine/status")
  public EngineStatusDto status(Authentication authentication) {
    List<String> roles = authentication.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .map(a -> a.replaceFirst("^ROLE_", ""))
        .toList();
    return engineStatusService.status(Roles.currentUsername(), roles);
  }

  /** Server-sent events: "snapshot" (status + positions) every few seconds and "order" on order status changes. */
  @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter stream() {
    return streamService.subscribe();
  }

  @PostMapping("/engine/restart")
  public Map<String, String> restart() {
    engineService.restartEngine();
    return Map.of("message", "Restarting " + engineService.getServiceName() + "...");
  }

  @PostMapping("/engine/stop")
  public Map<String, String> stop() {
    engineService.stopEngine();
    return Map.of("message", "Stopping " + engineService.getServiceName() + "...");
  }

  @PostMapping("/engine/start")
  public Map<String, String> start() {
    engineService.startEngine();
    return Map.of("message", "Starting " + engineService.getServiceName() + "...");
  }

  /** Starts the deploy unit (pull main, build, restart if anything changed); its output is in journalctl. */
  @PostMapping("/engine/deploy")
  public Map<String, String> deploy() {
    engineService.deployEngine();
    return Map.of("message", "Deploying latest main via " + engineService.getDeployServiceName()
        + ": pull, build, restart if anything changed...");
  }
}
