package com.my.tutipal_back.org;

import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.org.ClaimAttemptLimiter.RetryLater;
import com.my.tutipal_back.org.OrgDtos.ClaimRequest;
import com.my.tutipal_back.org.OrgDtos.ClaimResult;
import com.my.tutipal_back.org.OrgDtos.MyOrgs;

/** PT-134 사용자 기관 API: 명단 연결 코드 쓰기 · 내 기관. */
@RestController
@RequestMapping("/api/orgs")
class OrgMembershipController {

    private final OrgClaimService claims;
    private final OrgMembershipService membership;

    OrgMembershipController(OrgClaimService claims, OrgMembershipService membership) {
        this.claims = claims;
        this.membership = membership;
    }

    @PostMapping("/claim")
    public ClaimResult claim(@AuthenticationPrincipal OAuth2User me, @Valid @RequestBody ClaimRequest request) {
        return claims.claim(userId(me), request.code());
    }

    @GetMapping("/me")
    public MyOrgs me(@AuthenticationPrincipal OAuth2User me) {
        return membership.me(userId(me));
    }

    @ExceptionHandler(RetryLater.class)
    ResponseEntity<Map<String, Object>> retryLater(RetryLater error) {
        return ResponseEntity.status(error.getStatus())
                .header(HttpHeaders.RETRY_AFTER, Long.toString(error.retryAfterSeconds()))
                .body(Map.of("status", error.getStatus().value(), "message", error.getMessage()));
    }

    private static long userId(OAuth2User me) {
        return Long.parseLong(me.getName());
    }
}
