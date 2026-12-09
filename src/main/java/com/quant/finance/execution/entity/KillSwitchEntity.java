package com.quant.finance.execution.entity;

import com.quant.finance.execution.enums.KillSwitchAction;
import com.quant.finance.execution.enums.KillSwitchReason;
import com.quant.finance.execution.enums.KillSwitchScope;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * A kill switch for one scope: everything (GLOBAL), one strategy (scopeValue = strategy name) or one symbol. While
 * active, new orders in its scope are refused. The limits, when set, activate it automatically.
 */
@Entity
@Table(name = "kill_switch")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KillSwitchEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Integer id;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private KillSwitchScope scope;

  @Column(length = 200)
  private String scopeValue;

  @Column(name = "is_active", nullable = false)
  private boolean active;

  /** Why it was last activated. */
  @Enumerated(EnumType.STRING)
  @Column(length = 30)
  private KillSwitchReason reason;

  @Column(length = 500)
  private String reasonDetail;

  /** What activating does besides blocking new orders. */
  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 30)
  @Builder.Default
  private KillSwitchAction triggerAction = KillSwitchAction.BLOCK_NEW_ORDERS;

  /** Trip when today's loss in scope (realized + open unrealized) reaches this amount. */
  @Column(precision = 15, scale = 2)
  private BigDecimal maxDailyLoss;

  /** Trip when this many entry orders were placed within orderWindowMinutes. */
  private Integer maxOrderCount;

  /** Trip when this many orders got a broker error within orderWindowMinutes. */
  private Integer maxErrorCount;

  private Integer orderWindowMinutes;

  /** When both are set, an active switch only blocks between these server-local times (may wrap midnight). */
  private LocalTime scheduledStart;

  private LocalTime scheduledEnd;

  private LocalDateTime activatedAt;

  @Column(length = 64)
  private String activatedBy;

  private LocalDateTime deactivatedAt;

  @Column(length = 64)
  private String deactivatedBy;

  @CreationTimestamp
  @Column(nullable = false)
  private LocalDateTime createdAt;

  @UpdateTimestamp
  @Column(nullable = false)
  private LocalDateTime updatedAt;
}
