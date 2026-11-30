package com.my.tutipal_back.users.admin;

import java.time.Instant;
import java.util.List;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import com.my.tutipal_back.users.entity.Role;

/** PT-104 관리자 사용자 관리 · PT-121 관리자 지정 요청과 응답. providerId 는 내보내지 않는다. */
public final class AdminUserDtos {

    private AdminUserDtos() {
    }

    public enum ActionType { SUSPEND, UNSUSPEND, GRANT_ADMIN, REVOKE_ADMIN, BOOTSTRAP_ADMIN }

    /** until 이 없으면 해제할 때까지 정지. 해제(suspended=false)에서는 until 을 무시한다. */
    public record SuspensionRequest(@NotNull Boolean suspended, @NotNull @PositiveOrZero Long version,
                                    @NotBlank @Size(max = 300) String reason, Instant until) {
    }

    public record RoleRequest(@NotNull Role role, @NotNull @PositiveOrZero Long version,
                              @NotBlank @Size(max = 300) String reason) {
    }

    /** suspendedAt · suspendedUntil · suspensionReason 은 지금 정지 중일 때만 채운다. */
    public record Item(long id, String name, String provider, Role role, boolean suspended, Instant suspendedAt,
                       Instant suspendedUntil, String suspensionReason, long version) {
    }

    public record ItemPage(List<Item> items, Long nextBefore) {
    }

    /** actorId 가 null 이면 운영 환경 변수로 지정한 관리자 (BOOTSTRAP_ADMIN). */
    public record Action(long version, Long actorId, ActionType action, String reason, Instant suspendedUntil,
                         Instant createdAt) {
    }
}
