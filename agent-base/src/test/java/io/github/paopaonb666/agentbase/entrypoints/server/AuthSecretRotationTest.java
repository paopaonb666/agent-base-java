package io.github.paopaonb666.agentbase.entrypoints.server;

import org.junit.jupiter.api.Test;

import io.github.paopaonb666.agentbase.core.config.Secret;
import io.github.paopaonb666.agentbase.core.config.Settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** WP4 条目 126：MEMORY_AUTH_SECRET 逗号分隔多密钥轮换。 */
class AuthSecretRotationTest {

    private static Settings settings(String secret, int window) {
        Settings s = new Settings();
        s.memory.authSecret = Secret.of(secret);
        s.memory.authReplayWindowSeconds = window;
        return s;
    }

    @Test
    void acceptsAnyConfiguredSecretDuringRotation() {
        AuthBackends.HmacHeaderAuth auth = new AuthBackends.HmacHeaderAuth();
        Settings s = settings("new-secret, old-secret ,", 0);
        String newSig = AuthBackends.HmacHeaderAuth.hmacSha256Hex("new-secret", "alice");
        String oldSig = AuthBackends.HmacHeaderAuth.hmacSha256Hex("old-secret", "alice");
        assertEquals("alice", auth.authenticate("alice", newSig, null, null, s));
        assertEquals("alice", auth.authenticate("alice", oldSig, null, null, s));
        HttpError wrong = assertThrows(HttpError.class,
                () -> auth.authenticate("alice", "deadbeef", null, null, s));
        assertEquals(401, wrong.status());
    }

    @Test
    void rotationWorksWithReplayWindowAndTimestamp() {
        AuthBackends.HmacHeaderAuth auth = new AuthBackends.HmacHeaderAuth();
        Settings s = settings("new,old", 120);
        String message = "alice\n1000000\nn1";
        String oldSig = AuthBackends.HmacHeaderAuth.hmacSha256Hex("old", message);
        assertEquals("alice", auth.authenticate("alice", oldSig, "1000000", "n1", s, 1000000));
        String newSig = AuthBackends.HmacHeaderAuth.hmacSha256Hex("new", "alice\n1000000\nn2");
        assertEquals("alice", auth.authenticate("alice", newSig, "1000000", "n2", s, 1000000));
    }

    @Test
    void blankSecretListMeansUnauthenticated() {
        AuthBackends.HmacHeaderAuth auth = new AuthBackends.HmacHeaderAuth();
        Settings s = settings(" , ", 0);
        assertEquals("bob", auth.authenticate("bob", null, null, null, s));
    }
}
