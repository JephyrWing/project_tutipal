package com.my.tutipal_back.materials.service;

/**
 * PT-138: 자료 하나의 인덱싱이 DONE 으로 끝남 (인덱싱 트랜잭션 안에서 발행). 다른 도메인은
 * {@code @TransactionalEventListener(AFTER_COMMIT)} 로 받아 커밋된 청크를 읽는다.
 */
public record MaterialIndexed(Long sessionId, Long materialId) {
}
