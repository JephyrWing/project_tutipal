package com.my.tutipal_back.users.admin;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.common.auth.service.ActiveSessions;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.support.AfterCommit;
import com.my.tutipal_back.users.admin.AdminUserDtos.Action;
import com.my.tutipal_back.users.admin.AdminUserDtos.ActionType;
import com.my.tutipal_back.users.admin.AdminUserDtos.Item;
import com.my.tutipal_back.users.admin.AdminUserDtos.ItemPage;
import com.my.tutipal_back.users.admin.AdminUserDtos.RoleRequest;
import com.my.tutipal_back.users.admin.AdminUserDtos.SuspensionRequest;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-104 관리자 사용자 관리 · PT-121 관리자 지정 · 회수. 콘텐츠 관리(PT-109)와 같은 규칙:
 * 전역 ADMIN 만(DB 역할로 다시 확인), 사유 필수, 같은 상태로의 반복 요청은 기록 없이 성공, 이전 버전으로 다른 상태를 요청하면 409,
 * 상태와 조치 기록은 같은 트랜잭션.
 * <p>정지 · 역할 변경이 커밋되면 대상 계정의 로그인 세션을 모두 무효화한다 (탈퇴와 같은 계정별 잠금 안에서, SessionLogin 참고).
 * 세션이 무효화되면 SessionWebSocketGuard 가 STOMP 연결을, LiveKitProxy 주기 검사가 미디어 중계를 닫고 LiveKit 서버 API
 * (RoomService.RemoveParticipant)로 방에서 내보낸다. 정지 중에는 SessionLogin · 소셜 로그인이 새 로그인을 거절한다.
 */
@Service
@Transactional(readOnly = true)
class AdminUserService {

    private static final Logger log = LoggerFactory.getLogger(AdminUserService.class);
    private static final int PAGE_SIZE = 30;
    private static final int RECENT_ACTION_LIMIT = 20;
    private static final int MAX_QUERY_LENGTH = 50;

    private final AdminUserRepository accounts;
    private final UserService users;
    private final ActiveSessions sessions;

    AdminUserService(AdminUserRepository accounts, UserService users, ActiveSessions sessions) {
        this.accounts = accounts;
        this.users = users;
        this.sessions = sessions;
    }

    public ItemPage list(long actorId, String query, Long before) {
        requireAdmin(actorId);
        List<Item> rows = accounts.list(pattern(query), before, PAGE_SIZE + 1);
        if (rows.size() <= PAGE_SIZE) {
            return new ItemPage(rows, null);
        }
        List<Item> page = List.copyOf(rows.subList(0, PAGE_SIZE));
        return new ItemPage(page, page.getLast().id());
    }

    public List<Action> history(long actorId, long userId) {
        requireAdmin(actorId);
        accounts.find(userId).orElseThrow(AdminUserService::notFound);
        return accounts.history(userId, RECENT_ACTION_LIMIT);
    }

    @Transactional
    public void setSuspension(long actorId, long userId, SuspensionRequest request) {
        String reason = reason(request.reason());
        Item target = lock(actorId, userId).target();
        Instant until = request.until() == null ? null : request.until().truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (request.suspended()) {
            if (actorId == userId) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "본인 계정은 정지할 수 없어요");
            }
            if (target.role() == Role.ADMIN) {
                throw new ApiException(HttpStatus.CONFLICT, "관리자 권한을 먼저 회수한 뒤 정지해 주세요");
            }
            if (until != null && !until.isAfter(now.toInstant())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "정지 종료 시각은 지금 이후로 정해 주세요");
            }
            if (target.suspended() && Objects.equals(target.suspendedUntil(), until)) {
                return;
            }
        } else if (!target.suspended()) {
            return;
        }
        requireVersion(target, request.version());
        long version = target.version() + 1;
        if (request.suspended()) {
            accounts.suspend(userId, version, now, until, reason);
            accounts.record(userId, actorId, version, ActionType.SUSPEND, reason, until, now);
            endSessionsAfterCommit(userId);
        } else {
            accounts.unsuspend(userId, version, now);
            accounts.record(userId, actorId, version, ActionType.UNSUSPEND, reason, null, now);
        }
    }

    @Transactional
    public void setRole(long actorId, long userId, RoleRequest request) {
        String reason = reason(request.reason());
        Locked locked = lock(actorId, userId);
        Item target = locked.target();
        if (target.role() == request.role()) {
            return;
        }
        if (request.role() == Role.ADMIN && target.suspended()) {
            throw new ApiException(HttpStatus.CONFLICT, "정지를 해제한 뒤 관리자로 지정해 주세요");
        }
        requireVersion(target, request.version());
        if (request.role() == Role.USER && locked.activeAdminsExcept(userId) == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "마지막 관리자는 회수할 수 없어요. 다른 관리자를 먼저 지정해 주세요");
        }
        long version = target.version() + 1;
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        accounts.setRole(userId, version, request.role(), now);
        accounts.record(userId, actorId, version,
                request.role() == Role.ADMIN ? ActionType.GRANT_ADMIN : ActionType.REVOKE_ADMIN, reason, null, now);
        // 로그인 세션의 권한(ROLE_*)은 로그인 때 정해지므로, 바뀐 역할은 다시 로그인해야 적용된다.
        endSessionsAfterCommit(userId);
    }

    private record Locked(Item target, List<Item> rows) {
        long activeAdminsExcept(long userId) {
            return rows.stream().filter(row -> row.id() != userId && row.role() == Role.ADMIN && !row.suspended()).count();
        }
    }

    /** 요청자 · 대상 · ADMIN 행을 잠그고, 잠근 상태로 요청자가 아직 ADMIN 인지 다시 확인한다. */
    private Locked lock(long actorId, long userId) {
        List<Item> rows = accounts.lockForChange(actorId, userId);
        boolean admin = rows.stream().anyMatch(row -> row.id() == actorId && row.role() == Role.ADMIN && !row.suspended());
        if (!admin) {
            throw forbidden();
        }
        Item target = rows.stream().filter(row -> row.id() == userId).findFirst()
                .orElseThrow(AdminUserService::notFound);
        return new Locked(target, rows);
    }

    private void endSessionsAfterCommit(long userId) {
        AfterCommit.run(() -> sessions.exclusiveForUser(userId, () -> {
            int ended = sessions.invalidateUser(userId);
            if (ended > 0) log.info("관리자 조치로 사용자 {} 의 로그인 세션 {}개 종료", userId, ended);
        }));
    }

    private void requireAdmin(long actorId) {
        if (users.getUser(actorId).getRole() != Role.ADMIN) {
            throw forbidden();
        }
    }

    private static void requireVersion(Item target, long version) {
        if (target.version() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "다른 관리자가 이 계정을 바꿨어요. 최신 상태를 확인해 주세요");
        }
    }

    private static String reason(String raw) {
        String reason = raw == null ? "" : raw.strip();
        if (reason.isBlank() || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "조치 사유를 제어문자 없이 입력해 주세요");
        }
        return reason;
    }

    /** 이름 부분 검색. ILIKE 특수문자(%, _)와 이스케이프 문자(!)는 글자 그대로 찾는다. */
    static String pattern(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        String value = query.strip();
        if (value.length() > MAX_QUERY_LENGTH || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "검색어는 제어문자 없이 50자 이내로 입력해 주세요");
        }
        return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "관리자만 사용자를 관리할 수 있어요");
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "관리할 사용자를 찾을 수 없어요");
    }
}
