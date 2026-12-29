package com.quant.finance.execution.service;

/** An order filled completely, published once (IB repeats its Filled status). */
public record OrderFilledEvent(int brokerOrderId) {
}
