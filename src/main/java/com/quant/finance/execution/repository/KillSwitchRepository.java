package com.quant.finance.execution.repository;

import com.quant.finance.execution.entity.KillSwitchEntity;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface KillSwitchRepository extends JpaRepository<KillSwitchEntity, Integer> {

  List<KillSwitchEntity> findAllByActiveTrue();

  List<KillSwitchEntity> findAllByOrderByIdAsc();
}
