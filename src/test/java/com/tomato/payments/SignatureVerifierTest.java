package com.tomato.payments;

import com.tomato.common.ErrorCode;
import com.tomato.common.MutableClock;
import com.tomato.common.TomatoException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SignatureVerifierTest {

    private static final String OLD_SECRET = "whsec_old_secret";
    private static final String NEW_SECRET = "whsec_new_secret";

    private final Instant now = Instant.parse("2026-12-22T10:00:00Z");
    private final MutableClock clock = new MutableClock(now);
    private final SignatureVerifier verifier = new SignatureVerifier(new WebhookProperties(OLD_SECRET + "," + NEW_SECRET), clock);

    @Test
    void acceptsValidSignatureWithEitherRotatedSecret() {
        byte[] body = "{\"event_id\":\"e1\",\"order_id\":\"x\",\"amount\":100}".getBytes(StandardCharsets.UTF_8);
        String sigOld = sign(OLD_SECRET, now.getEpochSecond(), body);
        String sigNew = sign(NEW_SECRET, now.getEpochSecond(), body);

        assertThatCode(() -> verifier.verify(sigOld, body)).doesNotThrowAnyException();
        assertThatCode(() -> verifier.verify(sigNew, body)).doesNotThrowAnyException();
    }

    @Test
    void rejectsTamperedBodyAndWrongSecret() {
        byte[] body = "{\"amount\":100}".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "{\"amount\":100 }".getBytes(StandardCharsets.UTF_8);
        String sig = sign(NEW_SECRET, now.getEpochSecond(), body);

        assertThatThrownBy(() -> verifier.verify(sig, tampered))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.BAD_SIGNATURE);

        String wrong = sign("wrong_secret", now.getEpochSecond(), body);
        assertThatThrownBy(() -> verifier.verify(wrong, body))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.BAD_SIGNATURE);
    }

    @Test
    void rejectsStaleAndFutureTimestampsOutsideFiveMinutes() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String oldSig = sign(NEW_SECRET, now.getEpochSecond() - 301, body);
        String futureSig = sign(NEW_SECRET, now.getEpochSecond() + 301, body);

        assertThatThrownBy(() -> verifier.verify(oldSig, body))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.STALE_WEBHOOK);

        assertThatThrownBy(() -> verifier.verify(futureSig, body))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.STALE_WEBHOOK);
    }

    @Test
    void rejectsMissingAndMalformedHeaders() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> verifier.verify(null, body))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.BAD_SIGNATURE);
        assertThatThrownBy(() -> verifier.verify("t=notanumber,v1=deadbeef", body))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.BAD_SIGNATURE);
    }

    static String sign(String secret, long ts, byte[] body) {
        byte[] prefix = (ts + ".").getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, payload, 0, prefix.length);
        System.arraycopy(body, 0, payload, prefix.length, body.length);
        return "t=" + ts + ",v1=" + HexFormat.of().formatHex(SignatureVerifier.computeHmac(secret, payload));
    }
}
