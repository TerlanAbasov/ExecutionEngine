package com.quant.finance.execution.entity;

import static jakarta.persistence.EnumType.STRING;

import com.ib.client.OrderType;
import com.quant.finance.execution.enums.PositionType;
import com.quant.finance.execution.enums.StopMode;
import com.quant.finance.execution.enums.StrategyStatus;
import com.quant.finance.execution.enums.StrategyType;
import com.quant.finance.execution.enums.TakeProfitMode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

@Entity
@Table(name = "strategy")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class StrategyEntity {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Integer id;
  @Column(nullable = false, length = 200)
  private String name;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  private StrategyType type;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  private PositionType positionType;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  private OrderType buyOrderType;
  @Column(nullable = false, precision = 4, scale = 3)
  private BigDecimal buyLimitCeiling;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  private OrderType sellOrderType;
  @Column(nullable = false, precision = 5, scale = 3)
  private BigDecimal sellLimitFloor;
  @Column(nullable = false, precision = 15, scale = 2)
  private BigDecimal maxPositionAmount;
  /** Take-profit distance in percent (1.5 = 1.5%): the FIXED target, or where TRAIL_AFTER_TARGET tightens. */
  @Column(nullable = false, precision = 6, scale = 2)
  private BigDecimal takeProfitPercentage;
  /** Stop distance in percent (1.5 = 1.5%) for a FIXED stop and the fixed part of FIXED_THEN_TRAIL. */
  @Column(nullable = false, precision = 6, scale = 2)
  private BigDecimal stopLossPercentage;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  @Builder.Default
  private StopMode stopMode = StopMode.FIXED;
  /** Trail distance in percent for TRAILING and FIXED_THEN_TRAIL; when empty, stopLossPercentage is used. */
  @Column(precision = 6, scale = 2)
  private BigDecimal trailingStopPercentage;
  /** FIXED_THEN_TRAIL: the profit in percent from the entry at which the fixed stop starts trailing. */
  @Column(precision = 6, scale = 2)
  private BigDecimal trailActivationPercentage;
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  @Builder.Default
  private TakeProfitMode takeProfitMode = TakeProfitMode.FIXED;
  /** TRAIL_AFTER_TARGET: the tight trail in percent the stop switches to once the target is reached. */
  @Column(precision = 6, scale = 2)
  private BigDecimal lockInTrailingPercentage;
  /** Only ACTIVE strategies open positions; STOPPED ones may still close them; DELETED ones do nothing. */
  @Enumerated(STRING)
  @Column(nullable = false, length = 20)
  @Builder.Default
  private StrategyStatus status = StrategyStatus.ACTIVE;
  @Column(length = 500)
  private String description;
  @CreationTimestamp
  @Column(nullable = false)
  private LocalDateTime createdAt;
  @UpdateTimestamp
  @Column(nullable = false)
  private LocalDateTime updatedAt;
}
