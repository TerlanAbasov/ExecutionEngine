package com.quant.finance.execution.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.UpdateTimestamp;

/** A runtime parameter override, shared with DecisionEngine (which creates the table). */
@Entity
@Table(name = "app_param")
@Getter
@Setter
@NoArgsConstructor
public class AppParamEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 20)
  private String scope;

  @Column(name = "param_key", nullable = false, length = 100)
  private String paramKey;

  @Column(name = "param_value", nullable = false, length = 500)
  private String paramValue;

  @Column(length = 500)
  private String description;

  @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
  private LocalDateTime createdAt;

  @UpdateTimestamp
  @Column(name = "updated_at")
  private LocalDateTime updatedAt;

  @Column(name = "updated_by", length = 100)
  private String updatedBy;
}
