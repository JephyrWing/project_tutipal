package com.my.tutipal_back.learning.quiz.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.my.tutipal_back.learning.quiz.entity.QuizDraftApproval;

public interface QuizDraftApprovalRepository extends JpaRepository<QuizDraftApproval, Long> {
    Optional<QuizDraftApproval> findByIdAndSessionIdAndTeacherId(Long id, Long sessionId, Long teacherId);

    /** PT-138: 그 선생님의 아직 보내지 않은 사전 초안 (오래된 것부터). */
    @Query("select d from QuizDraftApproval d where d.sessionId = :sessionId and d.teacherId = :teacherId "
            + "and d.predraftRunId is not null and d.sentQuizId is null order by d.id")
    List<QuizDraftApproval> unsentPredrafts(@Param("sessionId") long sessionId, @Param("teacherId") long teacherId);

    @Modifying
    @Query("delete from QuizDraftApproval d where d.sessionId = :sessionId and d.sentQuizId is null")
    void deleteUnsent(@Param("sessionId") long sessionId);
}
