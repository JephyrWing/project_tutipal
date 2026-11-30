package com.my.tutipal_back.learning.quiz.controller;

import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.learning.quiz.service.QuizReuseService;
import com.my.tutipal_back.learning.quiz.service.QuizReuseService.Template;

@RestController
public class QuizReuseController {

    private final QuizReuseService reuse;

    public QuizReuseController(QuizReuseService reuse) {
        this.reuse = reuse;
    }

    @GetMapping("/api/sessions/{sessionId}/quizzes/reuse/{sourceSessionId}")
    public List<Template> templates(@AuthenticationPrincipal OAuth2User me,
                                    @PathVariable long sessionId, @PathVariable long sourceSessionId) {
        return reuse.templates(Long.parseLong(me.getName()), sessionId, sourceSessionId);
    }
}
