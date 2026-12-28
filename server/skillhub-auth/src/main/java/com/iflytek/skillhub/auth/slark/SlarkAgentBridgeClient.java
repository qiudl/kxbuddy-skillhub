package com.iflytek.skillhub.auth.slark;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceKey;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/**
 * REQ-20261227-0023 (SkillHub Phase 2 / PR-3, ai-proj #31602):
 * Authenticated backchannel client from SkillHub to KXBuddy for:
 *  1) Live manageable-agent discovery (`POST /api/internal/skillhub/agents/manageable`)
 *  2) Batch/single agent skill lifecycle (`POST /api/internal/skillhub/agents/lifecycle`)
 *  3) Risk-version Yank invalidation event (`POST /api/internal/skillhub/events/version-yanked`)
 */
public class SlarkAgentBridgeClient {
    private static final Set<String> VALID_ACTIONS = Set.of("install", "upgrade", "rollback", "remove");
    private static final int MAX_AGENT_RESPONSE_BYTES = 262_144;
    private static final int MAX_YANK_RESPONSE_BYTES = 16_384;

    private final SlarkBridgeSettings settings;
    private final String registryId;
    private final ObjectMapper json = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public SlarkAgentBridgeClient(SlarkBridgeSettings settings, String registryId) {
        if (settings == null || !SlarkNamespaceKey.validId(registryId)) {
            throw new IllegalArgumentException("Invalid Slark agent bridge configuration");
        }
        this.settings = settings;
        this.registryId = registryId;
    }

    public String registryId() {
        return registryId;
    }

    /**
     * Exact deterministic match for KXBuddy PG migration 577:
     * `'skillhub-' || sha256(int4send(len(registry)) || registry || int4send(len(skillId)) || skillId)`.
     */
    public static String deriveAssetId(String registryId, long upstreamSkillId) {
        if (registryId == null || registryId.isBlank() || upstreamSkillId <= 0) {
            throw new IllegalArgumentException("Invalid asset identity coordinates");
        }
        return "skillhub-" + sha256LengthPrefixed(registryId, Long.toString(upstreamSkillId));
    }

    /**
     * Exact deterministic match for KXBuddy PG migration 578:
     * `'skillhub-version-' || sha256(int4send(len(packageId)) || packageId || int4send(len(versionId)) || versionId)`.
     */
    public static String deriveVersionId(String assetId, long upstreamVersionId) {
        if (assetId == null || assetId.isBlank() || upstreamVersionId <= 0) {
            throw new IllegalArgumentException("Invalid version identity coordinates");
        }
        return "skillhub-version-" + sha256LengthPrefixed(assetId, Long.toString(upstreamVersionId));
    }

    static String sha256LengthPrefixed(String first, String second) {
        byte[] a = first.getBytes(StandardCharsets.UTF_8);
        byte[] b = second.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(4 + a.length + 4 + b.length);
        buf.putInt(a.length).put(a).putInt(b.length).put(b);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(buf.array());
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public JsonNode listManageableAgents(
            SlarkBridgeClient.Grant grant,
            String assetId,
            String versionId,
            String scopeKind,
            String scopeOwnerId) {
        long started = System.nanoTime();
        validateGrant(grant);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session", sessionMap(grant));
        Map<String, Object> skill = new LinkedHashMap<>();
        if (assetId != null && !assetId.isBlank()) {
            skill.put("assetId", assetId);
        }
        if (versionId != null && !versionId.isBlank()) {
            skill.put("versionId", versionId);
        }
        if (scopeKind != null && !scopeKind.isBlank()) {
            skill.put("scopeKind", scopeKind);
        }
        if (scopeOwnerId != null && !scopeOwnerId.isBlank()) {
            skill.put("scopeOwnerId", scopeOwnerId);
        }
        if (!skill.isEmpty()) {
            body.put("skill", skill);
        }
        return postAndParse(
                "/api/internal/skillhub/agents/manageable",
                body,
                started,
                Duration.ofSeconds(3),
                MAX_AGENT_RESPONSE_BYTES);
    }

    public JsonNode applyAgentLifecycle(
            SlarkBridgeClient.Grant grant,
            String action,
            String assetId,
            String versionId,
            List<Map<String, Object>> targets,
            String idempotencyKey) {
        long started = System.nanoTime();
        validateGrant(grant);
        if (action == null || !VALID_ACTIONS.contains(action)
                || assetId == null || assetId.isBlank()
                || targets == null || targets.isEmpty() || targets.size() > 50
                || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new SlarkBridgeFailure(400, "INVALID_CONTEXT");
        }
        Map<String, Object> skill = new LinkedHashMap<>();
        skill.put("assetId", assetId);
        if (versionId != null && !versionId.isBlank()) {
            skill.put("versionId", versionId);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session", sessionMap(grant));
        body.put("action", action);
        body.put("skill", skill);
        body.put("targets", targets);
        body.put("idempotencyKey", idempotencyKey);
        return postAndParse(
                "/api/internal/skillhub/agents/lifecycle",
                body,
                started,
                Duration.ofSeconds(15),
                MAX_AGENT_RESPONSE_BYTES);
    }

    public JsonNode notifyVersionYanked(
            String assetId,
            String versionId,
            String reason,
            String actorUserId,
            String eventId,
            long yankedAt) {
        long started = System.nanoTime();
        if (assetId == null || assetId.isBlank()
                || versionId == null || versionId.isBlank()
                || eventId == null || eventId.isBlank()) {
            throw new SlarkBridgeFailure(400, "INVALID_CONTEXT");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("registryId", registryId);
        body.put("assetId", assetId);
        body.put("versionId", versionId);
        if (reason != null && !reason.isBlank()) {
            body.put("reason", reason.length() > 500 ? reason.substring(0, 500) : reason);
        }
        if (actorUserId != null && !actorUserId.isBlank()) {
            body.put("actorUserId", actorUserId);
        }
        body.put("eventId", eventId);
        if (yankedAt > 0) {
            body.put("yankedAt", yankedAt);
        }
        return postAndParse(
                "/api/internal/skillhub/events/version-yanked",
                body,
                started,
                Duration.ofSeconds(5),
                MAX_YANK_RESPONSE_BYTES);
    }

    private static void validateGrant(SlarkBridgeClient.Grant grant) {
        if (grant == null
                || !SlarkNamespaceKey.validId(grant.subject())
                || grant.authVersion() < 0
                || !SlarkBridgeService.uuid(grant.bridgeSessionId())
                || grant.expiresAt() <= System.currentTimeMillis()) {
            throw new SlarkBridgeFailure(401, "SLARK_SESSION_INVALID");
        }
    }

    private static Map<String, Object> sessionMap(SlarkBridgeClient.Grant grant) {
        return Map.of(
                "bridgeSessionId", grant.bridgeSessionId(),
                "subject", grant.subject(),
                "authVersion", grant.authVersion());
    }

    private JsonNode postAndParse(
            String path,
            Object body,
            long started,
            Duration timeout,
            int maxResponseBytes) {
        try {
            var request = HttpRequest.newBuilder(URI.create(settings.slarkOrigin() + path))
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + settings.serviceToken())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
                    .build();
            var future = http.sendAsync(request, response -> new LimitedBody(maxResponseBytes));
            HttpResponse<byte[]> response;
            try {
                long remainingNanos = Math.max(1L, timeout.toNanos() - (System.nanoTime() - started));
                response = future.get(remainingNanos, TimeUnit.NANOSECONDS);
            } finally {
                if (!future.isDone()) {
                    future.cancel(true);
                }
            }
            if (response.statusCode() == 400) {
                throw new SlarkBridgeFailure(400, "INVALID_CONTEXT");
            }
            if (response.statusCode() == 401) {
                throw new SlarkBridgeFailure(401, "SLARK_SESSION_INVALID");
            }
            if (response.statusCode() == 403) {
                throw new SlarkBridgeFailure(403, "SLARK_SCOPE_DENIED");
            }
            String media = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (response.statusCode() != 200 || !media.equalsIgnoreCase("application/json")) {
                throw SlarkBridgeFailure.unavailable();
            }
            JsonNode parsed = json.readTree(response.body());
            if (!parsed.isObject() || !parsed.path("ok").isBoolean() || !parsed.get("ok").booleanValue()) {
                throw SlarkBridgeFailure.unavailable();
            }
            return parsed;
        } catch (SlarkBridgeFailure failure) {
            throw failure;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw SlarkBridgeFailure.unavailable();
        } catch (Exception failure) {
            throw SlarkBridgeFailure.unavailable();
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private final int limit;
        private Flow.Subscription subscription;
        private int size;

        LimitedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            this.subscription = value;
            delegate.onSubscribe(value);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > limit - size) {
                    subscription.cancel();
                    delegate.onError(SlarkBridgeFailure.unavailable());
                    return;
                }
                size += buffer.remaining();
            }
            delegate.onNext(buffers);
        }

        @Override
        public void onError(Throwable error) {
            delegate.onError(error);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }
}
