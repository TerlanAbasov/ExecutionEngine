package com.quant.finance.execution.repository;

import com.quant.finance.execution.entity.ExecutionEntity;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

public interface ExecutionRepository extends JpaRepository<ExecutionEntity, Long>,
    JpaSpecificationExecutor<ExecutionEntity> {

  /** Per strategy id: [strategyId, fills, realized PnL, commission]. Orders without a strategy are left out. */
  @Query("""
      SELECT o.strategy.id, COUNT(e), COALESCE(SUM(e.realizedPnl), 0), COALESCE(SUM(e.commission), 0)
      FROM ExecutionEntity e JOIN e.order o
      WHERE o.strategy IS NOT NULL
      GROUP BY o.strategy.id""")
  List<Object[]> sumByStrategy();


  Optional<ExecutionEntity> findByOrderId(int orderId);
  Optional<ExecutionEntity> findByExecId(String execId);
}
