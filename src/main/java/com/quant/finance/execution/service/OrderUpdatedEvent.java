package com.quant.finance.execution.service;

/** An order's status changed (from IB's orderStatus callback); pushed to EngineUI's live stream. */
public record OrderUpdatedEvent(Integer orderId, Integer brokerOrderId, String symbol, String status) {
}
