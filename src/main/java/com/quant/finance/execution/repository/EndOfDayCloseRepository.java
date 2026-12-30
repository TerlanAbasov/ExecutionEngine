package com.quant.finance.execution.repository;

import com.quant.finance.execution.entity.EndOfDayCloseEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EndOfDayCloseRepository extends JpaRepository<EndOfDayCloseEntity, Integer> {
}
