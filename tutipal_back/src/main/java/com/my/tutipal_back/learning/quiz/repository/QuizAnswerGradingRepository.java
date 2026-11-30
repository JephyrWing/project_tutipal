package com.my.tutipal_back.learning.quiz.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.my.tutipal_back.learning.quiz.entity.QuizAnswerGrading;

/** PT-142 grading history (V36 quiz_answer_gradings). */
public interface QuizAnswerGradingRepository extends JpaRepository<QuizAnswerGrading, Long> {

    List<QuizAnswerGrading> findByAnswerIdOrderByIdAsc(Long answerId);
}
