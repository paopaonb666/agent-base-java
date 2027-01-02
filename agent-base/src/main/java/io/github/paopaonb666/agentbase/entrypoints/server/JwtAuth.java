package io.github.paopaonb666.agentbase.entrypoints.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.paopaonb666.agentbase.core.config.Settings;
import io.github.paopaonb666.agentbase.core.security.Identity;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JWT 认证（可选）：支持 HS256/384/512（AUTH_JWT_SECRET）与 RS256（AUTH_JWT_JWKS_URL）。
 * 校验 exp/nbf、issuer、audience，并提取 sub/tenant_id/roles/scopes。
 */
public final class JwtAuth implements AuthBackends.AuthBackend {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long JWKS_TTL_MILLIS = 5 * 60 * 1000L;

    private record CachedJwks(long expiresAt, List<Map<String, Object>> keys) {}

    private final Map<String, CachedJwks> jwksCache = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    @Override
    public String authenticate(String userIdHeader, String sigHeader, String timestampHeader,
                               String nonceHeader, Settings settings) {
        return resolve(userIdHeader, sigHeader, timestampHeader, nonceHeader, settings).userId();
    }

    @Override
    public Identity resolve(String userIdHeader, String sigHeader, String timestampHeader,
                            String nonceHeader, Settings settings) {
        String token = extractToken(sigHeader);
        if (token.isEmpty()) {
            token = extractToken(userIdHeader);
        }
        if (token.isEmpty()) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "缺少 JWT Bearer Token");
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 格式非法");
        }
        JsonNode header;
        JsonNode claims;
        try {
            header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
            claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        } catch (Exception e) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 解码失败");
        }
        String alg = header.path("alg").asText("");
        verifySignature(alg, header.path("kid").asText(""), parts[0] + "." + parts[1],
                parts[2], settings);
        validateClaims(claims, settings);
        String userId = claims.path("sub").asText("");
        if (userId.isBlank()) {
            userId = claims.path("user_id").asText("");
        }
        if (userId.isBlank() || !AuthBackends.REQUEST_ID_RE.matcher(userId).matches()) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 缺少合法 sub");
        }
        String tenant = claims.path("tenant_id").asText("");
        if (tenant.isBlank()) {
            tenant = claims.path("tenant").asText("");
        }
        if (tenant.isBlank()) {
            tenant = settings == null || settings.governance.tenantDefault.isBlank()
                    ? "default" : settings.governance.tenantDefault;
        }
        Set<String> roles = claimSet(claims.get("roles"));
        if (roles.isEmpty()) {
            roles = Set.of("user");
        }
        Set<String> scopes = claimSet(claims.get("scope"));
        scopes.addAll(claimSet(claims.get("scopes")));
        return new Identity(tenant, userId, roles, scopes, "jwt");
    }

    private static String extractToken(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        if (value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return value.substring(7).trim();
        }
        return value;
    }

    private void validateClaims(JsonNode claims, Settings settings) {
        long now = Instant.now().getEpochSecond();
        if (claims.has("exp") && claims.get("exp").asLong(0) < now) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 已过期");
        }
        if (claims.has("nbf") && claims.get("nbf").asLong(0) > now + 60) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 尚未生效");
        }
        if (settings != null) {
            String issuer = settings.governance.jwtIssuer;
            if (issuer != null && !issuer.isBlank()
                    && !issuer.equals(claims.path("iss").asText(""))) {
                throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT issuer 不匹配");
            }
            String audience = settings.governance.jwtAudience;
            if (audience != null && !audience.isBlank()) {
                boolean matched = false;
                JsonNode aud = claims.get("aud");
                if (aud != null && aud.isArray()) {
                    for (JsonNode n : aud) {
                        if (audience.equals(n.asText())) matched = true;
                    }
                } else if (aud != null) {
                    matched = audience.equals(aud.asText());
                }
                if (!matched) {
                    throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT audience 不匹配");
                }
            }
        }
    }

    private void verifySignature(String alg, String kid, String signingInput,
                                 String signaturePart, Settings settings) {
        byte[] signature;
        try {
            signature = Base64.getUrlDecoder().decode(signaturePart);
        } catch (Exception e) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 签名编码非法");
        }
        String upper = alg.toUpperCase(Locale.ROOT);
        try {
            if (upper.startsWith("HS")) {
                String secret = settings == null ? "" : settings.governance.jwtSecret;
                if (secret == null || secret.isBlank()) {
                    throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT HS 校验未配置 AUTH_JWT_SECRET");
                }
                String macAlg = switch (upper) {
                    case "HS384" -> "HmacSHA384";
                    case "HS512" -> "HmacSHA512";
                    default -> "HmacSHA256";
                };
                Mac mac = Mac.getInstance(macAlg);
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), macAlg));
                byte[] expected = mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
                if (!java.security.MessageDigest.isEqual(expected, signature)) {
                    throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 签名无效");
                }
                return;
            }
            if (upper.startsWith("RS")) {
                String jwksUrl = settings == null ? "" : settings.governance.jwtJwksUrl;
                if (jwksUrl == null || jwksUrl.isBlank()) {
                    throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT RS 校验未配置 AUTH_JWT_JWKS_URL");
                }
                PublicKey key = resolveRsaKey(jwksUrl, kid);
                String sigAlg = switch (upper) {
                    case "RS384" -> "SHA384withRSA";
                    case "RS512" -> "SHA512withRSA";
                    default -> "SHA256withRSA";
                };
                Signature verifier = Signature.getInstance(sigAlg);
                verifier.initVerify(key);
                verifier.update(signingInput.getBytes(StandardCharsets.UTF_8));
                if (!verifier.verify(signature)) {
                    throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 签名无效");
                }
                return;
            }
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "不支持的 JWT alg: " + alg);
        } catch (HttpError e) {
            throw e;
        } catch (Exception e) {
            throw new HttpError(401, ErrorCode.UNAUTHORIZED, "JWT 校验失败: " + e.getMessage());
        }
    }

    private PublicKey resolveRsaKey(String jwksUrl, String kid) throws Exception {
        long now = System.currentTimeMillis();
        CachedJwks cached = jwksCache.get(jwksUrl);
        if (cached == null || cached.expiresAt() < now) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(jwksUrl))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("JWKS HTTP " + response.statusCode());
            }
            JsonNode root = MAPPER.readTree(response.body());
            List<Map<String, Object>> keys = new ArrayList<>();
            if (root.path("keys").isArray()) {
                for (JsonNode n : root.path("keys")) {
                    if ("RSA".equalsIgnoreCase(n.path("kty").asText())) {
                        keys.add(Map.of(
                                "kid", n.path("kid").asText(""),
                                "n", n.path("n").asText(""),
                                "e", n.path("e").asText("")));
                    }
                }
            }
            cached = new CachedJwks(now + JWKS_TTL_MILLIS, List.copyOf(keys));
            jwksCache.put(jwksUrl, cached);
        }
        Map<String, Object> selected = null;
        for (Map<String, Object> key : cached.keys()) {
            if (kid == null || kid.isBlank() || kid.equals(key.get("kid"))) {
                selected = key;
                break;
            }
        }
        if (selected == null && !cached.keys().isEmpty()) {
            selected = cached.keys().get(0);
        }
        if (selected == null) {
            throw new IllegalStateException("JWKS 无可用 RSA 公钥");
        }
        BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(String.valueOf(selected.get("n"))));
        BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(String.valueOf(selected.get("e"))));
        return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
    }

    private static Set<String> claimSet(JsonNode node) {
        Set<String> out = new LinkedHashSet<>();
        if (node == null || node.isNull()) return out;
        if (node.isArray()) {
            for (JsonNode item : node) {
                String value = item.asText("");
                if (!value.isBlank()) out.add(value);
            }
        } else {
            String raw = node.asText("");
            for (String part : raw.split("[,\\s]+")) {
                if (!part.isBlank()) out.add(part);
            }
        }
        return out;
    }
}
