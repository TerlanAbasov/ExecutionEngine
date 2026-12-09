package com.quant.finance.execution.controller;

import com.ib.client.OrderStatus;
import com.quant.finance.execution.dto.api.ExecutionDto;
import com.quant.finance.execution.dto.api.ManualOrderRequest;
import com.quant.finance.execution.security.Roles;
import com.quant.finance.execution.service.ManualOrderService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import com.quant.finance.execution.dto.api.OrderDto;
import com.quant.finance.execution.dto.api.PageDto;
import com.quant.finance.execution.service.ManagementQueryService;
import com.quant.finance.execution.service.OrderService;
import java.time.LocalDateTime;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrderController {

  private final ManagementQueryService queryService;
  private final OrderService orderService;
  private final ManualOrderService manualOrderService;

  /** Orders newest first, each with its fills. entriesOnly=true hides bracket take-profit/stop-loss children. */
  @GetMapping("/orders")
  public PageDto<OrderDto> orders(
      @RequestParam(required = false) OrderStatus status,
      @RequestParam(required = false) String symbol,
      @RequestParam(required = false) Integer strategyId,
      @RequestParam(required = false) String createdBy,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
      @RequestParam(defaultValue = "false") boolean entriesOnly,
      @PageableDefault(size = 50, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
    return queryService.orders(
        new ManagementQueryService.OrderFilter(status, symbol, strategyId, createdBy, from, to, entriesOnly),
        pageable);
  }

  /**
   * Places a stock order exactly as given (quantity, type, prices, time in force; no bracket). Answers 201 with the
   * saved order at once; the contract lookup and sending to IB follow, so watch its status. USER or ADMIN.
   */
  @PostMapping("/orders")
  @ResponseStatus(HttpStatus.CREATED)
  public OrderDto place(@Valid @RequestBody ManualOrderRequest request) {
    return manualOrderService.place(request, Roles.currentUsername());
  }

  @GetMapping("/orders/{id}")
  public OrderDto order(@PathVariable int id) {
    return queryService.order(id);
  }

  /** Sends IB a cancel for one working order (by IB's order id). */
  @PostMapping("/orders/{brokerOrderId}/cancel")
  public Map<String, String> cancel(@PathVariable int brokerOrderId) {
    orderService.cancelOrderBy(String.valueOf(brokerOrderId));
    return Map.of("message", "Cancel sent for order " + brokerOrderId + " (if it was still working)");
  }

  /** Sends IB a cancel for every working order. ADMIN only. */
  @PostMapping("/orders/cancel-open")
  public Map<String, String> cancelOpen() {
    orderService.cancelOpenOrders();
    return Map.of("message", "Cancel sent for all working orders");
  }

  @GetMapping("/executions")
  public PageDto<ExecutionDto> executions(
      @RequestParam(required = false) String symbol,
      @RequestParam(required = false) Integer strategyId,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
      @PageableDefault(size = 50, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
    return queryService.executions(symbol, strategyId, from, to, pageable);
  }
}
