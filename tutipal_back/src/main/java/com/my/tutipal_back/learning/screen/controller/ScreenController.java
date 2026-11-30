package com.my.tutipal_back.learning.screen.controller;

import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.learning.screen.dto.ScreenRequest;
import com.my.tutipal_back.learning.screen.service.ScreenService;

@RestController
@RequestMapping("/api/screen")
public class ScreenController {

    private final ScreenService service;

    public ScreenController(ScreenService service) {
        this.service = service;
    }

    /** 자동 분석은 구조화 결과, 구형 화면 질문은 {text}. 둘 다 사용자별 한도·수업 권한을 검사한다. */
    @PostMapping
    public Object describe(@AuthenticationPrincipal OAuth2User me,
                                        @Valid @RequestBody ScreenRequest request) {
        if (me == null) throw new com.my.tutipal_back.common.exception.ApiException(
                org.springframework.http.HttpStatus.UNAUTHORIZED, "로그인이 필요해요");
        long userId = Long.parseLong(me.getName());
        return request.automatic() ? service.analyze(userId, request) : Map.of("text", service.describe(userId, request));
    }
}
