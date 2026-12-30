package com.quant.finance.execution.entity;

import static jakarta.persistence.EnumType.STRING;

import com.ib.client.OrderStatus;
import com.ib.client.OrderType;
import com.ib.client.Types;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.TakeProfitMode;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

@Entity
@Table(name = "order")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OrderEntity {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Integer id;
  @Column(nullable = false)
  private Integer brokerOrderId;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "strategy_id",
      foreignKey = @ForeignKey(name = "fk_order_strategy"))
  private StrategyEntity strategy;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "alert_id")
  private AlertEntity alert;

  @Column(nullable = false, length = 32)
  private String symbol;
  private Integer contractId;
  private Integer parentOrderId;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  private Types.Action action;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  private OrderStatus status;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  private OrderType orderType;
  @Column(nullable = false)
  private Double quantity;
  @Column(precision = 15, scale = 2)
  private BigDecimal limitPrice;
  @Column(precision = 15, scale = 2)
  private BigDecimal takeProfitPrice;
  @Column(precision = 15, scale = 2)
  private BigDecimal stopLossPrice;
  /**
   * Set on entry orders that get protective children, and on those children: how the stop behaves. An entry with it
   * gets a bracket; an exit order (and anything placed before this existed) has none.
   */
  @Enumerated(STRING)
  @Column(length = 20)
  private StopMode stopMode;
  @Enumerated(STRING)
  @Column(length = 20)
  private TakeProfitMode takeProfitMode;
  /** A TRAIL child's trail in percent, as sent to IB. */
  @Column(precision = 6, scale = 2)
  private BigDecimal trailingPercent;
  /** An adjustable stop's trigger: when the price reaches it, IB turns the stop into a trailing stop. */
  @Column(precision = 15, scale = 4)
  private BigDecimal triggerPrice;
  /** The stop price the adjustment starts trailing from. */
  @Column(precision = 15, scale = 4)
  private BigDecimal adjustedStopPrice;
  /** The trail in percent after the adjustment. */
  @Column(precision = 6, scale = 2)
  private BigDecimal adjustedTrailingPercent;
  /** A trailing stop's current stop price, as IB last reported it (openOrder). */
  @Column(precision = 15, scale = 4)
  private BigDecimal reportedStopPrice;
  private LocalDateTime submittedAt;
  private LocalDateTime filledAt;
  @CreationTimestamp
  @Column(nullable = false)
  private LocalDateTime createdAt;
  @UpdateTimestamp
  @Column(nullable = false)
  private LocalDateTime updatedAt;
  private String errorMessage;
  /** Trace id of the command or alert that placed this order, so IB's later callbacks can log under it. */
  @Column(length = 32)
  private String traceId;

  /** Who placed the order: a username, decision-engine[/user], tradingview, telegram or system. */
  @Column(length = 64)
  private String createdBy;

  /** Send with IB's outsideRth (a limit order in pre-market or after-hours); per send, not stored. */
  @jakarta.persistence.Transient
  private boolean outsideRth;

  @OneToMany(mappedBy = "order", cascade = {CascadeType.PERSIST, CascadeType.MERGE},
      fetch = FetchType.LAZY)
  @Setter(AccessLevel.NONE)
  @Builder.Default
  private List<ExecutionEntity> executions = new ArrayList<>();

  public void addExecution(ExecutionEntity execution) {
    if (execution == null) {
      return;
    }

    this.executions.add(execution);
    execution.setOrder(this);
  }
}
