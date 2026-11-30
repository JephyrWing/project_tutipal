package com.my.tutipal_back.sessions.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.my.tutipal_back.sessions.entity.SessionParticipant;

public interface SessionParticipantRepository extends JpaRepository<SessionParticipant, Long> {

    Optional<SessionParticipant> findBySessionIdAndUserId(Long sessionId, Long userId);

    @Query(value = """
            SELECT EXISTS (SELECT 1 FROM session_rejoin_blocks WHERE session_id = :sessionId AND user_id = :userId)
            """, nativeQuery = true)
    boolean isRejoinBlocked(@Param("sessionId") Long sessionId, @Param("userId") Long userId);

    @Modifying
    @Query(value = "INSERT INTO session_rejoin_blocks (session_id, user_id) VALUES (:sessionId, :userId)",
            nativeQuery = true)
    void blockRejoin(@Param("sessionId") Long sessionId, @Param("userId") Long userId);

    List<SessionParticipant> findBySessionIdOrderByIdAsc(Long sessionId);

    List<SessionParticipant> findByUserId(Long userId);

    long countBySessionId(Long sessionId);

    long countBySessionIdAndRole(Long sessionId, com.my.tutipal_back.sessions.entity.SessionRole role);
}
