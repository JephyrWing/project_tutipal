package com.my.tutipal_back.users.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** PT-121: 서버가 뜬 뒤 운영 지정 목록의 기존 계정을 ADMIN 으로 올린다 (트랜잭션은 AdminBootstrap 프록시가 연다). */
@Component
class AdminBootstrapStartup {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapStartup.class);

    private final AdminBootstrap bootstrap;

    AdminBootstrapStartup(AdminBootstrap bootstrap) {
        this.bootstrap = bootstrap;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void apply() {
        if (bootstrap.size() == 0) {
            return;
        }
        int promoted = bootstrap.promoteListed();
        log.info("운영 지정 관리자 {}개 확인, 이번 시작에서 새로 지정 {}개", bootstrap.size(), promoted);
    }
}
