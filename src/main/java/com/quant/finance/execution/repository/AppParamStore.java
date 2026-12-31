package com.quant.finance.execution.repository;

import com.quant.finance.execution.model.AppParamRow;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * app_param through plain SQL, not JPA: DecisionEngine's migrations create the table, and with an entity Hibernate's
 * schema validation would stop ExecutionEngine from starting while the table is missing (as on 31 Dec). Without the
 * table every call throws a DataAccessException, which {@link com.quant.finance.execution.service.AppParamService}
 * treats as "no overrides".
 */
@Repository
public class AppParamStore {

  private static final RowMapper<AppParamRow> ROW = (rs, n) -> AppParamRow.builder()
      .scope(rs.getString("scope"))
      .paramKey(rs.getString("param_key"))
      .paramValue(rs.getString("param_value"))
      .description(rs.getString("description"))
      .updatedBy(rs.getString("updated_by"))
      .updatedAt(rs.getTimestamp("updated_at") != null ? rs.getTimestamp("updated_at").toLocalDateTime() : null)
      .build();

  private final JdbcTemplate jdbc;
  private final String table;

  public AppParamStore(JdbcTemplate jdbc, Environment environment) {
    this.jdbc = jdbc;
    String schema = environment.getProperty("spring.jpa.properties.hibernate.default_schema", "");
    this.table = schema.isBlank() ? "app_param" : schema.trim() + ".app_param";
  }

  public List<AppParamRow> findByScope(String scope) {
    return jdbc.query("SELECT scope, param_key, param_value, description, updated_by, updated_at FROM " + table
        + " WHERE scope = ?", ROW, scope);
  }

  public Optional<AppParamRow> findByScopeAndParamKey(String scope, String key) {
    return jdbc.query("SELECT scope, param_key, param_value, description, updated_by, updated_at FROM " + table
        + " WHERE scope = ? AND param_key = ?", ROW, scope, key).stream().findFirst();
  }

  /** Inserts the row, or updates the value of the one already there for its scope and key. */
  public AppParamRow save(AppParamRow row) {
    row.setUpdatedAt(java.time.LocalDateTime.now());
    jdbc.update("INSERT INTO " + table + " (scope, param_key, param_value, description, updated_by, updated_at)"
            + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (scope, param_key) DO UPDATE SET param_value ="
            + " EXCLUDED.param_value, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
        row.getScope(), row.getParamKey(), row.getParamValue(), row.getDescription(), row.getUpdatedBy(),
        Timestamp.valueOf(row.getUpdatedAt()));
    return row;
  }

  public void delete(AppParamRow row) {
    jdbc.update("DELETE FROM " + table + " WHERE scope = ? AND param_key = ?", row.getScope(), row.getParamKey());
  }
}
