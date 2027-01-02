package io.github.paopaonb666.agentbase.entrypoints.server;

import com.sun.net.httpserver.HttpServer;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.security.Identity;
import io.github.paopaonb666.agentbase.core.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-5 API Key / JWT 认证解析测试：覆盖对象/数组 API Key、Bearer 与
 * X-API-Key 提取、HS 签名与 claims 校验、RS256 + JWKS 验签、IdentityFilter
 * 身份上下文装配。
 */
class AuthModesTest {

    private static final String JWT_SECRET = "jwt-test-secret";

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hmacToken(String alg, String secret, String headerJson, String payloadJson)
            throws Exception {
        String signingInput = b64(headerJson.getBytes(StandardCharsets.UTF_8))
                + "." + b64(payloadJson.getBytes(StandardCharsets.UTF_8));
        String macAlg = switch (alg) {
            case "HS384" -> "HmacSHA384";
            case "HS512" -> "HmacSHA512";
            default -> "HmacSHA256";
        };
        Mac mac = Mac.getInstance(macAlg);
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), macAlg));
        return signingInput + "." + b64(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
    }

    private static String rsaToken(PrivateKey key, String kid, String payloadJson) throws Exception {
        String signingInput = b64(("{\"alg\":\"RS256\",\"kid\":\"" + kid + "\"}")
                .getBytes(StandardCharsets.UTF_8))
                + "." + b64(payloadJson.getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key);
        signer.update(signingInput.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + b64(signer.sign());
    }

    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            return Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return bytes;
    }

    private static int statusOf(Runnable action) {
        try {
            action.run();
            return 200;
        } catch (HttpError e) {
            return e.status();
        }
    }

    private static Settings jwtSettings() {
        Settings settings = new Settings();
        settings.governance.authMode = "jwt";
        settings.governance.jwtSecret = JWT_SECRET;
        settings.governance.jwtIssuer = "issuer-a";
        settings.governance.jwtAudience = "agent-base";
        return settings;
    }

    private static String claims(String sub, long exp) {
        return "{\"sub\":\"" + sub + "\",\"tenant_id\":\"t1\",\"roles\":[\"user\",\"admin\"],"
                + "\"scope\":\"runs:read runs:write\",\"iss\":\"issuer-a\",\"aud\":\"agent-base\","
                + "\"exp\":" + exp + "}";
    }

    @Test
    void apiKeyAuthParsesObjectAndArrayForms() {
        Settings settings = new Settings();
        settings.governance.apiKeysJson =
                "{\"k1\":{\"tenant_id\":\"t1\",\"user_id\":\"u1\",\"roles\":[\"operator\",\"admin\"]}}";
        AuthBackends.ApiKeyAuth objectAuth = new AuthBackends.ApiKeyAuth(settings);
        Identity id = objectAuth.resolve(null, "k1", null, null, settings);
        assertEquals("t1", id.tenantId());
        assertEquals("u1", id.userId());
        assertTrue(id.roles().contains("operator"));
        assertTrue(id.roles().contains("admin"));
        assertEquals("api_key", id.authMode());
        assertEquals("u1", objectAuth.authenticate(null, "k1", null, null, settings));
        // X-API-Key 透传路径：IdentityFilter 把 key 放在 userIdHeader 位置。
        assertEquals("u1", objectAuth.resolve("k1", null, null, null, settings).userId());
        assertEquals(401, statusOf(() -> objectAuth.resolve(null, "wrong", null, null, settings)));
        assertEquals(401, statusOf(() -> objectAuth.resolve(null, "", null, null, settings)));
        assertEquals(401, statusOf(() -> objectAuth.authenticate(null, null, null, null, settings)));

        AuthBackends.ApiKeyAuth arrayAuth = new AuthBackends.ApiKeyAuth(
                "[{\"key\":\"k2\",\"tenant_id\":\"t2\",\"user_id\":\"u2\",\"roles\":[\"reader\"]}]");
        Identity arrayId = arrayAuth.resolve(null, "k2", null, null, settings);
        assertEquals("t2", arrayId.tenantId());
        assertEquals("u2", arrayId.userId());
        assertTrue(arrayId.roles().contains("reader"));
        assertEquals(401, statusOf(() -> arrayAuth.resolve(null, "k1", null, null, settings)));

        assertThrows(IllegalArgumentException.class, () -> new AuthBackends.ApiKeyAuth("{bad-json"));
    }

    @Test
    void jwtHsVerifiesSignatureAndClaims() throws Exception {
        Settings settings = jwtSettings();
        long exp = Instant.now().getEpochSecond() + 300;
        String header = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
        String token = hmacToken("HS256", JWT_SECRET, header, claims("alice", exp));
        JwtAuth auth = new JwtAuth();

        Identity id = auth.resolve(null, "Bearer " + token, null, null, settings);
        assertEquals("alice", id.userId());
        assertEquals("t1", id.tenantId());
        assertEquals("jwt", id.authMode());
        assertTrue(id.roles().contains("admin"));
        assertTrue(id.scopes().contains("runs:read"));
        assertTrue(id.scopes().contains("runs:write"));
        assertEquals("alice", auth.authenticate(null, token, null, null, settings));
        // HS512 同样按 alg 选择 MAC。
        String hs512 = hmacToken("HS512", JWT_SECRET, "{\"alg\":\"HS512\"}", claims("alice", exp));
        assertEquals("alice", auth.resolve(null, "Bearer " + hs512, null, null, settings).userId());

        String wrongSecret = hmacToken("HS256", "other-secret", header, claims("alice", exp));
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + wrongSecret, null, null, settings)));
        String expired = hmacToken("HS256", JWT_SECRET, header,
                claims("alice", Instant.now().getEpochSecond() - 10));
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + expired, null, null, settings)));
        String wrongIssuer = hmacToken("HS256", JWT_SECRET, header,
                claims("alice", exp).replace("issuer-a", "issuer-b"));
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + wrongIssuer, null, null, settings)));
        String wrongAudience = hmacToken("HS256", JWT_SECRET, header,
                claims("alice", exp).replace("agent-base", "other-api"));
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + wrongAudience, null, null, settings)));
        String futureNbf = hmacToken("HS256", JWT_SECRET, header,
                claims("alice", exp).replaceFirst("\\{", "{\"nbf\":" + (Instant.now().getEpochSecond() + 300) + ","));
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + futureNbf, null, null, settings)));
        String badSub = hmacToken("HS256", JWT_SECRET, header, claims("bad user", exp));
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + badSub, null, null, settings)));
        String noneAlg = b64("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8))
                + "." + b64(claims("alice", exp).getBytes(StandardCharsets.UTF_8)) + ".";
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + noneAlg, null, null, settings)));
        assertEquals(401, statusOf(() -> auth.resolve(null, null, null, null, settings)));
        assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer not.a.jwt", null, null, settings)));
    }

    @Test
    void jwtRs256VerifiesAgainstJwks() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) keyPair.getPublic();
        String jwks = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"k1\",\"use\":\"sig\",\"alg\":\"RS256\","
                + "\"n\":\"" + b64(unsigned(publicKey.getModulus())) + "\","
                + "\"e\":\"" + b64(unsigned(publicKey.getPublicExponent())) + "\"}]}";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            Settings settings = new Settings();
            settings.governance.authMode = "jwt";
            settings.governance.jwtJwksUrl =
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
            long exp = Instant.now().getEpochSecond() + 300;
            String payload = "{\"sub\":\"bob\",\"tenant\":\"t2\",\"roles\":\"operator\","
                    + "\"exp\":" + exp + "}";
            String token = rsaToken(keyPair.getPrivate(), "k1", payload);
            JwtAuth auth = new JwtAuth();
            Identity id = auth.resolve(null, "Bearer " + token, null, null, settings);
            assertEquals("bob", id.userId());
            assertEquals("t2", id.tenantId());
            assertTrue(id.roles().contains("operator"));
            assertEquals("jwt", id.authMode());

            KeyPairGenerator otherGenerator = KeyPairGenerator.getInstance("RSA");
            otherGenerator.initialize(2048);
            KeyPair other = otherGenerator.generateKeyPair();
            String badToken = rsaToken(other.getPrivate(), "k1", payload);
            assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + badToken, null, null, settings)));
            String malformed = token.substring(0, token.length() - 2) + "!!";
            assertEquals(401, statusOf(() -> auth.resolve(null, "Bearer " + malformed, null, null, settings)));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void identityFilterExtractsApiKeyAndSetsTenantContext() throws Exception {
        Settings settings = new Settings();
        settings.governance.authMode = "api_key";
        settings.governance.apiKeysJson =
                "{\"k1\":{\"tenant_id\":\"t1\",\"user_id\":\"u1\",\"roles\":[\"user\"]}}";
        IdentityFilter filter = new IdentityFilter(settings, new AuthBackends.ApiKeyAuth(settings));

        MockHttpServletRequest bearerRequest = new MockHttpServletRequest("GET", "/v1/memory");
        bearerRequest.addHeader("Authorization", "Bearer k1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<Identity> seen = new AtomicReference<>();
        AtomicReference<String> forwardedSig = new AtomicReference<>();
        AtomicReference<String> forwardedUser = new AtomicReference<>();
        filter.doFilter(bearerRequest, response, (request, res) -> {
            seen.set((Identity) request.getAttribute(IdentityFilter.IDENTITY_ATTR));
            forwardedSig.set(((HttpServletRequest) request).getHeader("X-User-Sig"));
            forwardedUser.set(((HttpServletRequest) request).getHeader("X-User-Id"));
        });
        assertEquals("u1", seen.get().userId());
        assertEquals("t1", seen.get().tenantId());
        assertEquals("k1", forwardedSig.get());
        assertEquals(null, forwardedUser.get());
        assertEquals("default", TenantContext.currentUserId());

        MockHttpServletRequest headerRequest = new MockHttpServletRequest("GET", "/v1/memory");
        headerRequest.addHeader("X-API-Key", "k1");
        filter.doFilter(headerRequest, new MockHttpServletResponse(), (request, res) ->
                seen.set((Identity) request.getAttribute(IdentityFilter.IDENTITY_ATTR)));
        assertEquals("u1", seen.get().userId());

        MockHttpServletRequest unknown = new MockHttpServletRequest("GET", "/v1/memory");
        unknown.addHeader("Authorization", "Bearer wrong");
        assertThrows(HttpError.class, () -> filter.doFilter(
                unknown, new MockHttpServletResponse(), (request, res) -> { }));
        assertEquals("default", TenantContext.currentUserId());
    }
}
