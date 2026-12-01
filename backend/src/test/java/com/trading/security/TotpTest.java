package com.trading.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** RFC 6238 부록 B (SHA1) 시험 벡터의 하위 6자리. */
class TotpTest {

    static final String SECRET = Totp.base32("12345678901234567890".getBytes(StandardCharsets.US_ASCII));

    @Test
    void rfc6238Vectors() {
        assertThat(Totp.code(SECRET, Totp.step(Instant.ofEpochSecond(59)))).isEqualTo("287082");
        assertThat(Totp.code(SECRET, Totp.step(Instant.ofEpochSecond(1111111109)))).isEqualTo("081804");
        assertThat(Totp.code(SECRET, Totp.step(Instant.ofEpochSecond(1234567890)))).isEqualTo("005924");
        assertThat(Totp.code(SECRET, Totp.step(Instant.ofEpochSecond(2000000000)))).isEqualTo("279037");
    }

    @Test
    void base32RoundTrip() {
        byte[] b = "any secret bytes!".getBytes(StandardCharsets.UTF_8);
        assertThat(Totp.decodeBase32(Totp.base32(b))).isEqualTo(b);
    }

    @Test
    void windowAndReplay() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        long step = Totp.step(now);
        String prev = Totp.code(SECRET, step - 1);
        assertThat(Totp.verify(SECRET, prev, now, 0)).hasValue(step - 1);
        assertThat(Totp.verify(SECRET, Totp.code(SECRET, step - 2), now, 0)).isEmpty();
        // 이미 쓴 step 이하의 코드는 거부
        assertThat(Totp.verify(SECRET, prev, now, step - 1)).isEmpty();
        assertThat(Totp.verify(SECRET, "12345", now, 0)).isEmpty();
        assertThat(Totp.verify(SECRET, null, now, 0)).isEmpty();
    }

    @Test
    void cipherRoundTripAndTamper() {
        SecretCipher c = new SecretCipher("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        String enc = c.encrypt(SECRET);
        assertThat(enc).startsWith("v1:").doesNotContain(SECRET);
        assertThat(c.decrypt(enc)).isEqualTo(SECRET);
        SecretCipher other = new SecretCipher("HwECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> other.decrypt(enc)).isInstanceOf(IllegalStateException.class);
    }
}
