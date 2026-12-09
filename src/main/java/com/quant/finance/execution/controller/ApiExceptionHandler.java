package com.quant.finance.execution.controller;

import com.quant.finance.execution.service.ManualOrderService;
import com.quant.finance.execution.service.PositionCloseService;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/** Errors as {"message": "..."} so EngineUI can show them as they are. */
@Slf4j
@RestControllerAdvice
public class ApiExceptionHandler {

  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
    return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", String.valueOf(e.getReason())));
  }

  @ExceptionHandler(PositionCloseService.CloseRefusedException.class)
  public ResponseEntity<Map<String, String>> closeRefused(PositionCloseService.CloseRefusedException e) {
    return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(Map.of("message", e.getMessage()));
  }

  @ExceptionHandler(ManualOrderService.OrderRefusedException.class)
  public ResponseEntity<Map<String, String>> orderRefused(ManualOrderService.OrderRefusedException e) {
    return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(Map.of("message", e.getMessage()));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException e) {
    String message = e.getBindingResult().getFieldErrors().stream()
        .map(f -> f.getField() + " " + f.getDefaultMessage())
        .collect(Collectors.joining("; "));
    return ResponseEntity.badRequest().body(Map.of("message", message));
  }

  @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
      IllegalArgumentException.class})
  public ResponseEntity<Map<String, String>> badRequest(Exception e) {
    String message = e instanceof HttpMessageNotReadableException unreadable
        ? "Malformed request body: " + unreadable.getMostSpecificCause().getMessage()
        : e.getMessage();
    return ResponseEntity.badRequest().body(Map.of("message", String.valueOf(message)));
  }
}
