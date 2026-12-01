package com.my.tutipal_back.users.admin;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.users.admin.AdminUserDtos.Action;
import com.my.tutipal_back.users.admin.AdminUserDtos.ItemPage;
import com.my.tutipal_back.users.admin.AdminUserDtos.RoleRequest;
import com.my.tutipal_back.users.admin.AdminUserDtos.SuspensionRequest;

/** PT-104 · PT-121 관리자 사용자 관리. /api/admin/** 는 SecurityConfig 에서 ROLE_ADMIN 만, 서비스가 DB 역할로 다시 확인한다. */
@RestController
@RequestMapping("/api/admin/users")
class AdminUserController {

    private final AdminUserService service;

    AdminUserController(AdminUserService service) {
        this.service = service;
    }

    @GetMapping
    public ItemPage list(@AuthenticationPrincipal OAuth2User me, @RequestParam(required = false) String q,
                         @RequestParam(required = false) Long before) {
        return service.list(Long.parseLong(me.getName()), q, before);
    }

    @GetMapping("/{id}/history")
    public List<Action> history(@AuthenticationPrincipal OAuth2User me, @PathVariable long id) {
        return service.history(Long.parseLong(me.getName()), id);
    }

    @PutMapping("/{id}/suspension")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setSuspension(@AuthenticationPrincipal OAuth2User me, @PathVariable long id,
                              @Valid @RequestBody SuspensionRequest request) {
        service.setSuspension(Long.parseLong(me.getName()), id, request);
    }

    @PutMapping("/{id}/role")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setRole(@AuthenticationPrincipal OAuth2User me, @PathVariable long id,
                        @Valid @RequestBody RoleRequest request) {
        service.setRole(Long.parseLong(me.getName()), id, request);
    }
}
