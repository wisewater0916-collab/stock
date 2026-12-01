package com.trading.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 내용 해시. manifest·승인 계획·백테스트 이벤트 로그의 결정론 확인에 쓴다. */
public final class Hashing {
    private Hashing() {}

    public static String sha256(String canonical) {
        return sha256(canonical.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 누적 해시: 이벤트를 순서대로 접어 하나의 hash chain을 만든다. */
    public static final class Chain {
        private final MessageDigest md;

        public Chain() {
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        public Chain add(String line) {
            md.update(line.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
            return this;
        }

        public String hex() {
            try {
                return HexFormat.of().formatHex(((MessageDigest) md.clone()).digest());
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
