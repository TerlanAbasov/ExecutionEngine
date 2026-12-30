package com.quant.finance.execution.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.UpdateTimestamp;

/** The single row (id 1) of the end-of-day close setting: close every stock position before the regular close. */
@Entity
@Table(name = "end_of_day_close")
@Getter
@Setter
@NoArgsConstructor
public class EndOfDayCloseEntity {

  @Id
  private Integer id = 1;

  @Column(nullable = false)
  private boolean enabled;

  @Column(name = "minutes_before_close", nullable = false)
  private int minutesBeforeClose = 5;

  /** The New York trading day the positions were last closed on, so each day is closed once. */
  @Column(name = "last_run_date")
  private LocalDate lastRunDate;

  @Column(name = "updated_by", length = 100)
  private String updatedBy;

  @UpdateTimestamp
  @Column(name = "updated_at")
  private LocalDateTime updatedAt;
}
