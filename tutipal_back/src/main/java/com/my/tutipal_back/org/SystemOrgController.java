package com.my.tutipal_back.org;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.org.OrgDtos.AppointAdminRequest;
import com.my.tutipal_back.org.OrgDtos.CreateOrgRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgDtos.Member;
import com.my.tutipal_back.org.OrgDtos.OrgSummary;

/** PT-134 시스템 관리자 기관 API. /api/admin/** 는 SecurityConfig 가 ADMIN 으로 막고, 서비스가 한 번 더 확인한다. */
@RestController
@RequestMapping("/api/admin/orgs")
class SystemOrgController {

    private final SystemOrgService service;

    SystemOrgController(SystemOrgService service) {
        this.service = service;
    }

    @GetMapping
    public List<OrgSummary> list(@AuthenticationPrincipal OAuth2User me) {
        return service.orgs(userId(me));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OrgSummary create(@AuthenticationPrincipal OAuth2User me, @Valid @RequestBody CreateOrgRequest request) {
        return service.createOrg(userId(me), request);
    }

    @GetMapping("/{orgId}/admins")
    public List<Member> admins(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId) {
        return service.admins(userId(me), orgId);
    }

    @PostMapping("/{orgId}/admins")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedMember appoint(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                @Valid @RequestBody AppointAdminRequest request) {
        return service.appointAdmin(userId(me), orgId, request);
    }

    @DeleteMapping("/{orgId}/admins/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                       @PathVariable long memberId) {
        service.revokeAdmin(userId(me), orgId, memberId);
    }

    private static long userId(OAuth2User me) {
        return Long.parseLong(me.getName());
    }
}
