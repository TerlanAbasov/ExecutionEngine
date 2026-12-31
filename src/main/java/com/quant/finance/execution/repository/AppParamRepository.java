package com.quant.finance.execution.repository;

import com.quant.finance.execution.entity.AppParamEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AppParamRepository extends JpaRepository<AppParamEntity, Long> {

  List<AppParamEntity> findByScope(String scope);

  Optional<AppParamEntity> findByScopeAndParamKey(String scope, String paramKey);
}
