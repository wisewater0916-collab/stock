package com.trading.support;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/**
 * 통합 시험의 결과 확인용 조회. 운영 코드와 같이 SQL은 XML(src/test/resources/mapper/test/TestQueryMapper.xml)에 둔다.
 * 선택 조건(null이면 조건 없음)은 XML의 &lt;if&gt;로 처리한다.
 */
@Mapper
public interface TestQueryMapper {

    long positionQuantity(@Param("account") String account, @Param("symbol") String symbol);

    long activeReservations(@Param("account") String account, @Param("intentId") UUID intentId);

    String orderState(UUID intentId);

    long executions(@Param("account") String account, @Param("source") String source);

    /** 조건이 null이면 거르지 않는다. */
    long intents(@Param("account") String account, @Param("session") LocalDate session, @Param("side") String side,
                 @Param("role") String role, @Param("orderType") String orderType, @Param("quantity") Long quantity,
                 @Param("stopPrice") BigDecimal stopPrice);

    long acknowledgedOrders(@Param("account") String account, @Param("role") String role,
                            @Param("orderType") String orderType, @Param("quantity") long quantity);

    String jobStatus(String runKey);

    int jobAttempts(String runKey);

    long navRows(String account);

    long unmatchedReconciliations(String account);

    Map<String, Object> latestPlan(@Param("account") String account, @Param("session") LocalDate session);

    void insertAdjustment(@Param("account") String account, @Param("amount") BigDecimal amount,
                          @Param("reference") String reference);

    int updateBarClose(String provider);

    int deletePayloads(String provider);
}
