package com.trading.security;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Optional;

public interface AppUserRepository extends JpaRepository<AppUser, Long> {

    Optional<AppUser> findByUsername(String username);

    /** 로그인 시도 카운트·TOTP step 갱신은 행 잠금 아래에서 한다 (동시 시도 경합 방지). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AppUser> findForUpdateByUsername(String username);

    boolean existsByTotpEnabledTrue();
}
