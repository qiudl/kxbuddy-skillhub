package com.iflytek.skillhub.auth.slark;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceKey;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/** REQ-20261013-0021 M1-09. Uncached scope facts from a fixed Slark authority.
 * This client grants no asset permission and is not an activation switch. The caller must
 * obtain the grant from its trusted session binding and the namespace from its repository. */
public final class SlarkScopeAuthorityClient {
    private final SlarkBridgeSettings settings;
    private final String registryId;
    private final ObjectMapper json = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public SlarkScopeAuthorityClient(SlarkBridgeSettings settings, String registryId) {
        if (settings == null || !SlarkNamespaceKey.validId(registryId))
            throw new IllegalArgumentException("Invalid scope authority configuration");
        this.settings = settings;
        this.registryId = registryId;
    }

    /** Immutable, single-call facts; membershipRole is null for public/personal scopes.
     * membershipRevision is an opaque decimal string, not an asset-maintainer grant. */
    public record Facts(String subject, SlarkNamespaceKey scope, String namespaceId,
                        boolean platformAdmin, String membershipRole, String membershipRevision) {}

    public record PromotionFacts(String hop, String subject, String sourceScopeKind, String targetScopeKind,
                                 boolean platformAdmin, String sourceRole, String targetRole, boolean eligible) {}

    public record PromotionTarget(String scopeKind, String ownerId, Long namespaceId,
                                  String namespaceSlug, String displayName, String actorTargetRole) {}

    private static final Set<String> VALID_HOPS = Set.of(
            "personal_to_project", "project_to_organization", "organization_to_public");
    private static final Set<String> VALID_PROMOTION_ACTIONS = Set.of("submit", "review", "revoke");

    public PromotionFacts checkPromotion(SlarkBridgeClient.Grant grant, String action,
                                         SlarkNamespaceBinding source, SlarkNamespaceBinding target) {
        long started = System.nanoTime();
        try {
            if (grant == null || !SlarkNamespaceKey.validId(grant.subject()) || grant.authVersion() < 0
                    || !SlarkBridgeService.uuid(grant.bridgeSessionId()) || grant.expiresAt() <= System.currentTimeMillis()
                    || action == null || !VALID_PROMOTION_ACTIONS.contains(action)
                    || source == null || target == null
                    || !registryId.equals(source.registryId()) || !registryId.equals(target.registryId())
                    || !decimal(source.namespaceId(), false) || !decimal(target.namespaceId(), false))
                throw unavailable();
            var sourceKey = new SlarkNamespaceKey(registryId, source.scopeKind(), source.ownerId());
            var targetKey = new SlarkNamespaceKey(registryId, target.scopeKind(), target.ownerId());
            if (!sourceKey.namespaceSlug().equals(source.namespaceSlug())
                    || !targetKey.namespaceSlug().equals(target.namespaceSlug())) throw unavailable();
            var body = Map.of(
                    "session", Map.of("bridgeSessionId", grant.bridgeSessionId(),
                            "subject", grant.subject(), "authVersion", grant.authVersion()),
                    "action", action,
                    "source", Map.of("scope", scopeJson(sourceKey), "namespaceId", source.namespaceId()),
                    "target", Map.of("scope", scopeJson(targetKey), "namespaceId", target.namespaceId()));
            HttpResponse<byte[]> response = postBounded("/api/internal/skillhub/scopes/promotion-check", body, started, 4096);
            if (response.statusCode() == 400) throw new SlarkBridgeFailure(400, "INVALID_PROMOTION_HOP");
            if (response.statusCode() == 401) throw new SlarkBridgeFailure(401, "SLARK_SESSION_INVALID");
            if (response.statusCode() == 403) throw new SlarkBridgeFailure(403, "SLARK_SCOPE_DENIED");
            String media = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (response.statusCode() != 200 || !media.equalsIgnoreCase("application/json")) throw unavailable();
            JsonNode value = json.readTree(response.body());
            requireFields(value, "ok", "hop", "actor", "sourceRole", "targetRole", "sourceBinding", "targetBinding", "eligible");
            if (!value.path("ok").isBoolean() || !value.get("ok").booleanValue()
                    || !value.path("eligible").isBoolean() || !value.get("eligible").booleanValue()
                    || !value.path("hop").isTextual() || !VALID_HOPS.contains(value.get("hop").textValue()))
                throw unavailable();
            String hop = value.get("hop").textValue();
            if (!hopMatches(hop, sourceKey.scopeKind(), targetKey.scopeKind())) throw unavailable();
            JsonNode actor = value.get("actor");
            verifyActor(actor, grant.subject());
            String sourceRole = optionalRole(value.get("sourceRole"));
            String targetRole = optionalRole(value.get("targetRole"));
            verifyBindingCoordinate(value.get("targetBinding"), targetKey, target.namespaceId());
            JsonNode srcCoord = value.get("sourceBinding");
            if (action.equals("submit")) {
                verifyBindingCoordinate(srcCoord, sourceKey, source.namespaceId());
            } else if (!srcCoord.isNull()) {
                verifyBindingCoordinate(srcCoord, sourceKey, source.namespaceId());
            }
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(3) || grant.expiresAt() <= System.currentTimeMillis())
                throw unavailable();
            return new PromotionFacts(hop, grant.subject(), sourceKey.scopeKind(), targetKey.scopeKind(),
                    actor.get("platformAdmin").booleanValue(), sourceRole, targetRole, true);
        } catch (SlarkBridgeFailure failure) { throw failure; }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (Exception failure) { throw unavailable(); }
    }

    public List<PromotionTarget> listPromotionTargets(SlarkBridgeClient.Grant grant, SlarkNamespaceBinding source) {
        long started = System.nanoTime();
        try {
            if (grant == null || !SlarkNamespaceKey.validId(grant.subject()) || grant.authVersion() < 0
                    || !SlarkBridgeService.uuid(grant.bridgeSessionId()) || grant.expiresAt() <= System.currentTimeMillis()
                    || source == null || !registryId.equals(source.registryId()) || !decimal(source.namespaceId(), false))
                throw unavailable();
            var sourceKey = new SlarkNamespaceKey(registryId, source.scopeKind(), source.ownerId());
            if (!sourceKey.namespaceSlug().equals(source.namespaceSlug())) throw unavailable();
            var body = Map.of(
                    "session", Map.of("bridgeSessionId", grant.bridgeSessionId(),
                            "subject", grant.subject(), "authVersion", grant.authVersion()),
                    "source", Map.of("scope", scopeJson(sourceKey), "namespaceId", source.namespaceId()));
            HttpResponse<byte[]> response = postBounded("/api/internal/skillhub/scopes/promotion-targets", body, started, 65536);
            if (response.statusCode() == 400) throw new SlarkBridgeFailure(400, "INVALID_CONTEXT");
            if (response.statusCode() == 401) throw new SlarkBridgeFailure(401, "SLARK_SESSION_INVALID");
            if (response.statusCode() == 403) throw new SlarkBridgeFailure(403, "SLARK_SCOPE_DENIED");
            String media = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (response.statusCode() != 200 || !media.equalsIgnoreCase("application/json")) throw unavailable();
            JsonNode value = json.readTree(response.body());
            requireFields(value, "ok", "targets");
            if (!value.path("ok").isBoolean() || !value.get("ok").booleanValue() || !value.get("targets").isArray())
                throw unavailable();
            List<PromotionTarget> results = new ArrayList<>();
            for (JsonNode item : value.get("targets")) {
                requireFields(item, "scope", "namespaceId", "namespaceSlug", "displayName", "actorTargetRole");
                JsonNode scopeNode = item.get("scope");
                if (scopeNode == null || !scopeNode.isObject() || !scopeNode.path("kind").isTextual()) throw unavailable();
                String kind = scopeNode.get("kind").textValue();
                if (!hopMatches(expectedHop(sourceKey.scopeKind(), kind), sourceKey.scopeKind(), kind)) throw unavailable();
                String ownerId;
                if (kind.equals("public")) {
                    requireFields(scopeNode, "kind");
                    ownerId = "public";
                } else {
                    requireFields(scopeNode, "kind", "ownerId");
                    if (!scopeNode.path("ownerId").isTextual()) throw unavailable();
                    ownerId = scopeNode.get("ownerId").textValue();
                }
                if (!item.path("namespaceId").isTextual() || !decimal(item.get("namespaceId").textValue(), false)
                        || !item.path("namespaceSlug").isTextual() || !item.path("displayName").isTextual())
                    throw unavailable();
                var targetKey = new SlarkNamespaceKey(registryId, kind, ownerId);
                if (!targetKey.namespaceSlug().equals(item.get("namespaceSlug").textValue())) throw unavailable();
                String actorTargetRole = optionalRole(item.get("actorTargetRole"));
                results.add(new PromotionTarget(kind, ownerId, Long.parseLong(item.get("namespaceId").textValue()),
                        targetKey.namespaceSlug(), item.get("displayName").textValue(), actorTargetRole));
            }
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(3) || grant.expiresAt() <= System.currentTimeMillis())
                throw unavailable();
            return List.copyOf(results);
        } catch (SlarkBridgeFailure failure) { throw failure; }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (Exception failure) { throw unavailable(); }
    }

    private HttpResponse<byte[]> postBounded(String path, Object body, long started, int maxBytes) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(settings.slarkOrigin() + path))
                .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer " + settings.serviceToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        var future = http.sendAsync(request, response -> new LimitedBody(maxBytes));
        try {
            return future.get(Math.max(1, TimeUnit.SECONDS.toNanos(3) - (System.nanoTime() - started)), TimeUnit.NANOSECONDS);
        } finally { if (!future.isDone()) future.cancel(true); }
    }

    private static Map<String, String> scopeJson(SlarkNamespaceKey key) {
        return key.scopeKind().equals("public") ? Map.of("kind", "public")
                : Map.of("kind", key.scopeKind(), "ownerId", key.ownerId());
    }

    private static void verifyActor(JsonNode actor, String expectedSubject) {
        requireFields(actor, "userId", "active", "platformAdmin", "synthetic", "accountType");
        if (!equalsText(actor, "userId", expectedSubject) || !equalsText(actor, "accountType", "human")
                || !actor.path("active").isBoolean() || !actor.get("active").booleanValue()
                || !actor.path("synthetic").isBoolean() || actor.get("synthetic").booleanValue()
                || !actor.path("platformAdmin").isBoolean()) throw unavailable();
    }

    private void verifyBindingCoordinate(JsonNode coordinate, SlarkNamespaceKey key, String expectedNamespaceId) {
        requireFields(coordinate, "registryId", "scopeKind", "ownerId", "namespaceId", "namespaceSlug", "membershipRevision");
        if (!equalsText(coordinate, "registryId", registryId) || !equalsText(coordinate, "scopeKind", key.scopeKind())
                || !equalsText(coordinate, "ownerId", key.ownerId()) || !equalsText(coordinate, "namespaceId", expectedNamespaceId)
                || !equalsText(coordinate, "namespaceSlug", key.namespaceSlug())
                || !coordinate.path("membershipRevision").isTextual()
                || !decimal(coordinate.get("membershipRevision").textValue(), true)) throw unavailable();
    }

    private static String optionalRole(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isTextual() || !Set.of("owner", "admin", "member").contains(node.textValue())) throw unavailable();
        return node.textValue();
    }

    private static String expectedHop(String sourceKind, String targetKind) {
        if ("personal".equals(sourceKind) && "project".equals(targetKind)) return "personal_to_project";
        if ("project".equals(sourceKind) && "organization".equals(targetKind)) return "project_to_organization";
        if ("organization".equals(sourceKind) && "public".equals(targetKind)) return "organization_to_public";
        return "";
    }

    private static boolean hopMatches(String hop, String sourceKind, String targetKind) {
        return !hop.isEmpty() && hop.equals(expectedHop(sourceKind, targetKind));
    }

    public Facts check(SlarkBridgeClient.Grant grant, SlarkNamespaceBinding binding) {
        long started = System.nanoTime();
        try {
            if (grant == null || !SlarkNamespaceKey.validId(grant.subject()) || grant.authVersion() < 0
                    || !SlarkBridgeService.uuid(grant.bridgeSessionId()) || grant.expiresAt() <= System.currentTimeMillis()
                    || binding == null || !registryId.equals(binding.registryId()) || !decimal(binding.namespaceId(), false))
                throw unavailable();
            var key = new SlarkNamespaceKey(registryId, binding.scopeKind(), binding.ownerId());
            if (!key.namespaceSlug().equals(binding.namespaceSlug())) throw unavailable();
            Map<String, String> scope = key.scopeKind().equals("public") ? Map.of("kind", "public")
                    : Map.of("kind", key.scopeKind(), "ownerId", key.ownerId());
            var body = Map.of("session", Map.of("bridgeSessionId", grant.bridgeSessionId(),
                    "subject", grant.subject(), "authVersion", grant.authVersion()),
                    "scope", scope, "namespaceId", binding.namespaceId());
            var request = HttpRequest.newBuilder(URI.create(settings.slarkOrigin() + "/api/internal/skillhub/scopes/check"))
                    .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer " + settings.serviceToken())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var future = http.sendAsync(request, response -> new LimitedBody());
            HttpResponse<byte[]> response;
            try {
                response = future.get(Math.max(1, TimeUnit.SECONDS.toNanos(3) - (System.nanoTime() - started)), TimeUnit.NANOSECONDS);
            } finally { if (!future.isDone()) future.cancel(true); }
            if (response.statusCode() == 401) throw new SlarkBridgeFailure(401, "SLARK_SESSION_INVALID");
            if (response.statusCode() == 403) throw new SlarkBridgeFailure(403, "SLARK_SCOPE_DENIED");
            String media = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (response.statusCode() != 200 || !media.equalsIgnoreCase("application/json")) throw unavailable();
            JsonNode value = json.readTree(response.body());
            requireFields(value, "ok", "scope", "actor", "membership", "binding");
            if (!value.path("ok").isBoolean() || !value.get("ok").booleanValue()
                    || !json.valueToTree(scope).equals(value.get("scope"))) throw unavailable();
            JsonNode actor = value.get("actor");
            requireFields(actor, "userId", "active", "platformAdmin", "synthetic", "accountType");
            if (!equalsText(actor, "userId", grant.subject()) || !equalsText(actor, "accountType", "human")
                    || !actor.path("active").isBoolean() || !actor.get("active").booleanValue()
                    || !actor.path("synthetic").isBoolean() || actor.get("synthetic").booleanValue()
                    || !actor.path("platformAdmin").isBoolean()) throw unavailable();
            JsonNode member = value.get("membership");
            String role = null;
            if (Set.of("organization", "project").contains(key.scopeKind())) {
                requireFields(member, "userId", "scope", "role", "active");
                if (!equalsText(member, "userId", grant.subject()) || !json.valueToTree(scope).equals(member.get("scope"))
                        || !member.path("active").isBoolean() || !member.get("active").booleanValue()
                        || !member.path("role").isTextual()
                        || !Set.of("owner", "admin", "member").contains(member.get("role").textValue())) throw unavailable();
                role = member.get("role").textValue();
            } else if (!member.isNull() || (key.scopeKind().equals("personal") && !key.ownerId().equals(grant.subject()))) {
                throw unavailable();
            }
            JsonNode coordinate = value.get("binding");
            requireFields(coordinate, "registryId", "scopeKind", "ownerId", "namespaceId", "namespaceSlug", "membershipRevision");
            if (!equalsText(coordinate, "registryId", registryId) || !equalsText(coordinate, "scopeKind", key.scopeKind())
                    || !equalsText(coordinate, "ownerId", key.ownerId()) || !equalsText(coordinate, "namespaceId", binding.namespaceId())
                    || !equalsText(coordinate, "namespaceSlug", key.namespaceSlug())
                    || !coordinate.path("membershipRevision").isTextual()
                    || !decimal(coordinate.get("membershipRevision").textValue(), true)) throw unavailable();
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(3) || grant.expiresAt() <= System.currentTimeMillis())
                throw unavailable();
            return new Facts(grant.subject(), key, binding.namespaceId(), actor.get("platformAdmin").booleanValue(),
                    role, coordinate.get("membershipRevision").textValue());
        } catch (SlarkBridgeFailure failure) { throw failure; }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (Exception failure) { throw unavailable(); }
    }

    private static boolean decimal(String value, boolean zero) {
        if (value == null || !value.matches(zero ? "0|[1-9][0-9]{0,18}" : "[1-9][0-9]{0,18}")) return false;
        try { Long.parseLong(value); return true; } catch (NumberFormatException invalid) { return false; }
    }
    private static void requireFields(JsonNode value, String... fields) {
        if (value == null || !value.isObject() || value.size() != fields.length) throw unavailable();
        for (String field : fields) if (!value.has(field)) throw unavailable();
    }
    private static boolean equalsText(JsonNode value, String field, String expected) {
        return value.path(field).isTextual() && expected.equals(value.get(field).textValue());
    }
    private static SlarkBridgeFailure unavailable() { return new SlarkBridgeFailure(503, "SLARK_SCOPE_UNAVAILABLE"); }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private final int maxBytes;
        private Flow.Subscription subscription;
        private int size;
        LimitedBody() { this(4096); }
        LimitedBody(int maxBytes) { this.maxBytes = maxBytes; }
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        public void onSubscribe(Flow.Subscription value) { subscription = value; delegate.onSubscribe(value); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > maxBytes - size) { subscription.cancel(); delegate.onError(unavailable()); return; }
                size += buffer.remaining();
            }
            delegate.onNext(buffers);
        }
        public void onError(Throwable error) { delegate.onError(error); }
        public void onComplete() { delegate.onComplete(); }
    }
}
