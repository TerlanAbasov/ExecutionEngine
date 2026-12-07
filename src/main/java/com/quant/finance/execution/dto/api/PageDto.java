package com.quant.finance.execution.dto.api;

import java.util.List;
import java.util.function.Function;
import org.springframework.data.domain.Page;

/** A page of results in a stable JSON shape (Spring's Page isn't meant to be serialized). */
public record PageDto<T>(List<T> content, int page, int size, long totalElements, int totalPages) {

  public static <E, T> PageDto<T> of(Page<E> page, Function<E, T> mapper) {
    return new PageDto<>(page.getContent().stream().map(mapper).toList(), page.getNumber(), page.getSize(),
        page.getTotalElements(), page.getTotalPages());
  }
}
