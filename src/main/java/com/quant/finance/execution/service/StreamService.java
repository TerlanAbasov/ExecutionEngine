package com.quant.finance.execution.service;

import com.quant.finance.execution.dto.api.PositionDto;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Server-sent events for EngineUI: a "snapshot" (status + positions) on connect and every few seconds, and an "order"
 * event whenever IB reports an order status change.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StreamService {

  private static final long TIMEOUT_MILLIS = 30 * 60 * 1000L; // clients reconnect after this

  private final EngineStatusService engineStatusService;
  private final PositionService positionService;
  private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();

  public SseEmitter subscribe() {
    SseEmitter emitter = new SseEmitter(TIMEOUT_MILLIS);
    emitter.onCompletion(() -> emitters.remove(emitter));
    emitter.onTimeout(() -> emitters.remove(emitter));
    emitter.onError(e -> emitters.remove(emitter));
    emitters.add(emitter);
    send(emitter, "snapshot", snapshot());
    return emitter;
  }

  @Scheduled(fixedDelayString = "${application.params.streamSnapshotDelay:5000}")
  public void broadcastSnapshot() {
    if (!emitters.isEmpty()) {
      broadcast("snapshot", snapshot());
    }
  }

  @EventListener
  public void onOrderUpdated(OrderUpdatedEvent event) {
    if (!emitters.isEmpty()) {
      broadcast("order", event);
    }
  }

  private Map<String, Object> snapshot() {
    return Map.of(
        "status", engineStatusService.status(null, List.of()),
        "positions", positionService.getAll().stream().map(PositionDto::of).toList());
  }

  private void broadcast(String name, Object data) {
    for (SseEmitter emitter : emitters) {
      send(emitter, name, data);
    }
  }

  private void send(SseEmitter emitter, String name, Object data) {
    try {
      synchronized (emitter) {
        emitter.send(SseEmitter.event().name(name).data(data));
      }
    } catch (IOException | IllegalStateException e) {
      emitters.remove(emitter);
      emitter.completeWithError(e);
    }
  }
}
