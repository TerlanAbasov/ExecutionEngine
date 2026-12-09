package com.quant.finance.execution.repository;

import com.ib.client.OrderStatus;
import com.quant.finance.execution.entity.OrderEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

public interface OrderRepository extends JpaRepository<OrderEntity, Integer>,
    JpaSpecificationExecutor<OrderEntity> {

  /** Per strategy id: [strategyId, entry orders, filled entry orders]. */
  @Query("""
      SELECT o.strategy.id, COUNT(o), SUM(CASE WHEN o.status = com.ib.client.OrderStatus.Filled THEN 1 ELSE 0 END)
      FROM OrderEntity o
      WHERE o.strategy IS NOT NULL AND o.parentOrderId IS NULL
      GROUP BY o.strategy.id""")
  List<Object[]> countEntriesByStrategy();

  /** The newest order for a symbol that belongs to a strategy (used to attribute a manual close). */
  Optional<OrderEntity> findFirstBySymbolAndStrategyIsNotNullOrderByCreatedAtDesc(String symbol);

  Optional<OrderEntity> findByBrokerOrderId(int brokerOrderId);

  List<OrderEntity> findBySymbol(String symbol);

  List<OrderEntity> findBySymbolAndStatusIn(String symbol, List<OrderStatus> statuses);

  List<OrderEntity> findByStatusIn(List<OrderStatus> statuses);

  Optional<OrderEntity> findByExecutions_ExecId(String executionId);

  @Query("SELECT MAX(o.brokerOrderId) FROM OrderEntity o")
  Integer findMaxBrokerOrderId();

}
