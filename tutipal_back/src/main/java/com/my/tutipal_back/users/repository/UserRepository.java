package com.my.tutipal_back.users.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.my.tutipal_back.users.entity.User;

public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByProviderAndProviderId(String provider, String providerId);

    /**
     * PT-121 운영 지정(TUTIPAL_ADMIN_BOOTSTRAP): 아직 ADMIN 이 아니고 탈퇴 · 정지 중이 아닌 계정만 ADMIN 으로 올린다.
     * 0 = 이미 ADMIN(멱등)이거나 탈퇴 · 정지 중. 영속성 컨텍스트를 비우므로 이어서 findById 하면 바뀐 역할을 읽는다.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(nativeQuery = true, value = """
            UPDATE users SET role = 'ADMIN', admin_version = admin_version + 1, updated_at = CURRENT_TIMESTAMP
            WHERE id = :id AND role <> 'ADMIN' AND provider <> 'withdrawn'
              AND NOT (suspended_at IS NOT NULL AND (suspended_until IS NULL OR suspended_until > CURRENT_TIMESTAMP))
            """)
    int promoteToAdmin(@Param("id") Long id);
}
