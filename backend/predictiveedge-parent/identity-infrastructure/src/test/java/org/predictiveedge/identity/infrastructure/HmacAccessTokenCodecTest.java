package org.predictiveedge.identity.infrastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.identity.domain.IdentityFailure;

class HmacAccessTokenCodecTest {
    @Test
    void refreshCredentialIsPurposeBoundAndStopsWorkingAtMidnight() {
        var codec = new HmacAccessTokenCodec("a".repeat(32));
        UUID userId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        Instant midnight = Instant.parse("2026-07-14T18:30:00Z");
        Instant beforeMidnight = midnight.minusSeconds(1);
        String access = codec.issue(userId, sessionId, midnight);
        String refresh = codec.issueRefresh(userId, sessionId, midnight);

        assertEquals(sessionId, codec.verifyRefresh(refresh, beforeMidnight).sessionId());
        assertThrows(IdentityFailure.class, () -> codec.verify(refresh, beforeMidnight));
        assertThrows(IdentityFailure.class, () -> codec.verifyRefresh(access, beforeMidnight));
        assertThrows(IdentityFailure.class, () -> codec.verifyRefresh(refresh, midnight));
    }
}
