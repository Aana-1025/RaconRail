package dev.reconrail.investigations.run;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class FindingCursor {
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final int BODY_BYTES = 26;
    private final byte[] key = new byte[32];
    private final Clock clock;

    record Position(FindingService.Classification classification, UUID id) {}

    FindingCursor(Clock clock) {
        this.clock = clock;
        new SecureRandom().nextBytes(key);
    }

    String encode(String scope, Position position) {
        byte[] body = ByteBuffer.allocate(BODY_BYTES).put((byte) 1)
                .putLong(clock.instant().getEpochSecond() + 900)
                .put((byte) position.classification().ordinal())
                .putLong(position.id().getMostSignificantBits())
                .putLong(position.id().getLeastSignificantBits()).array();
        return ENCODER.encodeToString(body) + "." + ENCODER.encodeToString(mac(scope, body));
    }

    Position decode(String scope, String token) {
        if (token.length() > 2048) throw RunProblem.invalidCursor();
        String[] parts = token.split("\\.", -1);
        if (parts.length != 2) throw RunProblem.invalidCursor();
        try {
            byte[] body = Base64.getUrlDecoder().decode(parts[0]);
            byte[] signature = Base64.getUrlDecoder().decode(parts[1]);
            if (body.length != BODY_BYTES || !ENCODER.encodeToString(body).equals(parts[0])
                    || !ENCODER.encodeToString(signature).equals(parts[1])
                    || !MessageDigest.isEqual(mac(scope, body), signature)) throw RunProblem.invalidCursor();
            ByteBuffer data = ByteBuffer.wrap(body);
            if (data.get() != 1 || clock.instant().getEpochSecond() >= data.getLong()) {
                throw RunProblem.invalidCursor();
            }
            var classifications = FindingService.Classification.values();
            int classification = Byte.toUnsignedInt(data.get());
            if (classification >= classifications.length) throw RunProblem.invalidCursor();
            return new Position(classifications[classification], new UUID(data.getLong(), data.getLong()));
        } catch (IllegalArgumentException ex) {
            throw RunProblem.invalidCursor();
        }
    }

    private byte[] mac(String scope, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(scope.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) 0);
            return mac.doFinal(body);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
