package com.my.tutipal_back.org;

import org.springframework.stereotype.Service;

import com.my.tutipal_back.org.OrgDtos.ClaimResult;

/** PT-134 POST /api/orgs/claim 진입점: 계정별 실패 제한 안에서 연결 트랜잭션을 연다. */
@Service
public class OrgClaimService {

    private final ClaimAttemptLimiter limiter;
    private final OrgMembershipService membership;

    OrgClaimService(ClaimAttemptLimiter limiter, OrgMembershipService membership) {
        this.limiter = limiter;
        this.membership = membership;
    }

    public ClaimResult claim(long userId, String code) {
        return limiter.attempt(userId, () -> membership.claim(userId, code));
    }
}
