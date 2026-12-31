package com.quant.finance.execution.repository;

import com.quant.finance.execution.entity.ExecutionEntity;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ExecutionRepository extends JpaRepository<ExecutionEntity, Long>,
    JpaSpecificationExecutor<ExecutionEntity> {

  /** Per strategy id: [strategyId, fills, realized PnL, commission]. Orders without a strategy are left out. */
  @Query("""
      SELECT o.strategy.id, COUNT(e), COALESCE(SUM(e.realizedPnl), 0), COALESCE(SUM(e.commission), 0)
      FROM ExecutionEntity e JOIN e.order o
      WHERE o.strategy IS NOT NULL
      GROUP BY o.strategy.id""")
  List<Object[]> sumByStrategy();


  /** The symbol's fills since {@code since}, oldest first, with their orders and strategies loaded. */
  @Query("""
      SELECT e FROM ExecutionEntity e JOIN FETCH e.order o LEFT JOIN FETCH o.strategy
      WHERE o.symbol = :symbol AND e.createdAt >= :since
      ORDER BY e.createdAt, e.id""")
  List<ExecutionEntity> findBySymbolSince(@Param("symbol") String symbol, @Param("since") LocalDateTime since);

  /** The symbols with a fill since {@code since}. */
  @Query("SELECT DISTINCT o.symbol FROM ExecutionEntity e JOIN e.order o WHERE e.createdAt >= :since")
  List<String> symbolsFilledSince(@Param("since") LocalDateTime since);

  Optional<ExecutionEntity> findByOrderId(int orderId);
  Optional<ExecutionEntity> findByExecId(String execId);
}
