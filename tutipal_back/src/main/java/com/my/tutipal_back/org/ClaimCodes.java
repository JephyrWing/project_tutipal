package com.my.tutipal_back.org;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

/**
 * PT-134 명단 연결 코드: 헷갈리는 글자(0 O 1 I L)를 뺀 31자 알파벳 12자리 (약 59비트), 보여 줄 때는 XXXX-XXXX-XXXX.
 * 서버에는 정규화한 코드의 SHA-256(hex) 만 저장한다. 엔트로피가 높고 일회용 · 만료 · 시도 제한이 있으므로 느린 해시는 쓰지 않는다
 * (조회는 해시 그대로 유일 인덱스로 한다).
 */
final class ClaimCodes {

    static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    static final int LENGTH = 12;
    private static final int GROUP = 4;
    private static final SecureRandom RANDOM = new SecureRandom();

    private ClaimCodes() {
    }

    /** 사용자에게 한 번만 보여 줄 코드 (하이픈 포함). */
    static String generate() {
        StringBuilder sb = new StringBuilder(LENGTH + LENGTH / GROUP);
        for (int i = 0; i < LENGTH; i++) {
            if (i > 0 && i % GROUP == 0) {
                sb.append('-');
            }
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /** 공백 · 하이픈을 빼고 대문자로. 모양이 맞지 않으면 null (해시도 조회도 하지 않는다). */
    static String normalize(String input) {
        if (input == null) {
            return null;
        }
        String code = input.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        if (code.length() != LENGTH) {
            return null;
        }
        for (int i = 0; i < code.length(); i++) {
            if (ALPHABET.indexOf(code.charAt(i)) < 0) {
                return null;
            }
        }
        return code;
    }

    static String hash(String normalized) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
