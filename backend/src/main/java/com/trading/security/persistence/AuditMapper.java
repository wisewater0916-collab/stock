package com.trading.security.persistence;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 보안 감사 기록 (추가 전용 tb_audit_event). SQL은 mapper/security/AuditMapper.xml. */
@Mapper
public interface AuditMapper {

    void insert(@Param("actor") String actor, @Param("action") String action, @Param("target") String target,
                @Param("detail") String detailJson);
}
