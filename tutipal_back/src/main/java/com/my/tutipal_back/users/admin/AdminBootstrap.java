package com.my.tutipal_back.users.admin;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.repository.UserRepository;

/**
 * PT-121 첫 관리자 지정. 운영자가 환경 변수 TUTIPAL_ADMIN_BOOTSTRAP(설정 tutipal.admin.bootstrap)에
 * {@code provider:providerId} 를 쉼표로 적으면, 그 계정이 로그인할 때와 서버가 시작할 때 ADMIN 으로 올리고 조치 기록
 * (BOOTSTRAP_ADMIN, 요청자 없음)을 남긴다. 이미 ADMIN 이면 아무것도 하지 않는다 (멱등). 값은 저장소에 커밋하지 않는다.
 * <ul>
 *   <li>목록에 남아 있는 계정은 관리자 화면에서 회수해도 다음 로그인 · 재시작 때 다시 ADMIN 이 된다. 회수하려면 목록에서 먼저 뺀다.</li>
 *   <li>탈퇴했거나 정지 중인 계정은 올리지 않는다 (ADMIN 은 정지 상태가 아니라는 규칙 유지).</li>
 *   <li>형식이 틀린 항목이 있으면 서버 시작을 막는다 (잘못 적은 값이 조용히 무시되지 않게). 로그에는 값을 남기지 않는다.</li>
 * </ul>
 */
@Component
public class AdminBootstrap {

    static final String REASON = "운영 환경 변수 지정 (TUTIPAL_ADMIN_BOOTSTRAP)";
    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);
    private static final Pattern ENTRY = Pattern.compile("^(google|naver|kakao|dev):([^\\s,:]{1,100})$");

    private record Entry(String provider, String providerId) {
    }

    private final Set<Entry> listed;
    private final AdminUserRepository accounts;
    private final UserRepository users;

    AdminBootstrap(@Value("${tutipal.admin.bootstrap:}") String configured, AdminUserRepository accounts,
                   UserRepository users) {
        this.listed = parse(configured);
        this.accounts = accounts;
        this.users = users;
    }

    private static Set<Entry> parse(String configured) {
        Set<Entry> entries = new LinkedHashSet<>();
        if (configured == null || configured.isBlank()) {
            return Set.of();
        }
        String[] parts = configured.split(",");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].strip();
            if (part.isEmpty()) {
                continue;
            }
            Matcher matcher = ENTRY.matcher(part);
            if (!matcher.matches()) {
                throw new IllegalStateException("tutipal.admin.bootstrap " + (i + 1)
                        + "번째 항목은 provider:providerId 형식이어야 해요 (provider: google · naver · kakao · dev)");
            }
            entries.add(new Entry(matcher.group(1), matcher.group(2)));
        }
        return Set.copyOf(entries);
    }

    public int size() {
        return listed.size();
    }

    boolean isListed(String provider, String providerId) {
        return listed.contains(new Entry(provider, providerId));
    }

    /** 로그인(UserService.upsert) 트랜잭션 안에서 부른다. 이번에 ADMIN 으로 올렸으면 true (호출자는 계정을 다시 읽어야 한다). */
    @Transactional
    public boolean promoteIfListed(User user) {
        if (user.isWithdrawn() || !isListed(user.getProvider(), user.getProviderId())) {
            return false;
        }
        return promote(user.getId());
    }

    /** 서버 시작 때: 목록의 계정 중 이미 가입한 계정을 올린다. 올린 수를 돌려준다. */
    @Transactional
    public int promoteListed() {
        int promoted = 0;
        for (Entry entry : listed) {
            var user = users.findByProviderAndProviderId(entry.provider(), entry.providerId());
            if (user.isPresent() && promote(user.get().getId())) {
                promoted++;
            }
        }
        return promoted;
    }

    private boolean promote(Long userId) {
        if (users.promoteToAdmin(userId) == 0) {
            return false;
        }
        accounts.recordBootstrap(userId, REASON);
        log.info("운영 환경 변수 지정으로 사용자 {} 를 관리자로 지정", userId);
        return true;
    }
}
