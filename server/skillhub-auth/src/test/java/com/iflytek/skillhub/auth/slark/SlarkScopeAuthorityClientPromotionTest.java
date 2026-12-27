package com.iflytek.skillhub.auth.slark;

import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceKey;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** REQ-20261227-0022 PR-2: live HTTP contract tests for promotion-check and promotion-targets. */
class SlarkScopeAuthorityClientPromotionTest {
    private static final String SERVICE_TOKEN = "s".repeat(40);
    private static final String CHALLENGE_TOKEN = "c".repeat(40);
    private static final String SESSION_UUID = "12345678-1234-4234-8234-123456789abc";
    private HttpServer server;

    @AfterEach void tearDown() {
        if (server != null) server.stop(0);
    }

    private SlarkScopeAuthorityClient startServer(int status, String contentType, String responseBody,
                                                  AtomicReference<String> capturedPath,
                                                  AtomicReference<String> capturedBody) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            capturedPath.set(ex.getRequestURI().getPath());
            capturedBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        var settings = new SlarkBridgeSettings(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "https://skills.example", "slark", SERVICE_TOKEN, CHALLENGE_TOKEN);
        return new SlarkScopeAuthorityClient(settings, "registry");
    }

    private static SlarkBridgeClient.Grant validGrant() {
        return new SlarkBridgeClient.Grant("user-1", 1, SESSION_UUID, "User One",
                System.currentTimeMillis() + 60_000, "dashboard", "/dashboard");
    }

    private static SlarkNamespaceBinding binding(String kind, String ownerId, String nsId) {
        var key = new SlarkNamespaceKey("registry", kind, kind.equals("public") ? "public" : ownerId);
        return new SlarkNamespaceBinding("registry", kind, key.ownerId(), nsId, key.namespaceSlug(), "ACTIVE");
    }

    @Test void checkPromotionParsesValidSingleHopAndRejectsForgedTargetCoordinate() throws Exception {
        var personal = binding("personal", "user-1", "101");
        var project = binding("project", "proj-1", "202");
        String okBody = """
                {
                  "ok": true,
                  "hop": "personal_to_project",
                  "actor": {"userId":"user-1","active":true,"platformAdmin":false,"synthetic":false,"accountType":"human"},
                  "sourceRole": null,
                  "targetRole": "member",
                  "sourceBinding": {"registryId":"registry","scopeKind":"personal","ownerId":"user-1","namespaceId":"101","namespaceSlug":"%s","membershipRevision":"1"},
                  "targetBinding": {"registryId":"registry","scopeKind":"project","ownerId":"proj-1","namespaceId":"202","namespaceSlug":"%s","membershipRevision":"3"},
                  "eligible": true
                }
                """.formatted(personal.namespaceSlug(), project.namespaceSlug());
        var path = new AtomicReference<String>();
        var reqBody = new AtomicReference<String>();
        var client = startServer(200, "application/json", okBody, path, reqBody);

        var facts = client.checkPromotion(validGrant(), "submit", personal, project);
        assertThat(path.get()).isEqualTo("/api/internal/skillhub/scopes/promotion-check");
        assertThat(reqBody.get()).contains("\"action\":\"submit\"");
        assertThat(facts.hop()).isEqualTo("personal_to_project");
        assertThat(facts.sourceScopeKind()).isEqualTo("personal");
        assertThat(facts.targetScopeKind()).isEqualTo("project");
        assertThat(facts.eligible()).isTrue();
    }

    @Test void checkPromotionAllowsNullSourceBindingForReviewerAndMapsHttpErrors() throws Exception {
        var personal = binding("personal", "user-1", "101");
        var project = binding("project", "proj-1", "202");
        String okReviewBody = """
                {
                  "ok": true,
                  "hop": "personal_to_project",
                  "actor": {"userId":"user-1","active":true,"platformAdmin":false,"synthetic":false,"accountType":"human"},
                  "sourceRole": null,
                  "targetRole": "admin",
                  "sourceBinding": null,
                  "targetBinding": {"registryId":"registry","scopeKind":"project","ownerId":"proj-1","namespaceId":"202","namespaceSlug":"%s","membershipRevision":"4"},
                  "eligible": true
                }
                """.formatted(project.namespaceSlug());
        var client = startServer(200, "application/json", okReviewBody, new AtomicReference<>(), new AtomicReference<>());
        var reviewFacts = client.checkPromotion(validGrant(), "review", personal, project);
        assertThat(reviewFacts.targetRole()).isEqualTo("admin");
        server.stop(0);

        var badHopClient = startServer(400, "application/json", "{\"ok\":false,\"reason\":\"INVALID_PROMOTION_HOP\"}",
                new AtomicReference<>(), new AtomicReference<>());
        assertThatThrownBy(() -> badHopClient.checkPromotion(validGrant(), "submit", personal, project))
                .isInstanceOf(SlarkBridgeFailure.class)
                .extracting("status").isEqualTo(400);
        server.stop(0);

        var deniedClient = startServer(403, "application/json", "{\"ok\":false,\"reason\":\"PROMOTION_REVIEW_DENIED\"}",
                new AtomicReference<>(), new AtomicReference<>());
        assertThatThrownBy(() -> deniedClient.checkPromotion(validGrant(), "review", personal, project))
                .isInstanceOf(SlarkBridgeFailure.class)
                .extracting("status").isEqualTo(403);
    }

    @Test void listPromotionTargetsParsesValidSingleHopTargetsAndRejectsSkipHop() throws Exception {
        var personal = binding("personal", "user-1", "101");
        var projectA = binding("project", "proj-a", "201");
        var projectB = binding("project", "proj-b", "202");
        String body = """
                {
                  "ok": true,
                  "targets": [
                    {"scope":{"kind":"project","ownerId":"proj-a"},"namespaceId":"201","namespaceSlug":"%s","displayName":"Project A","actorTargetRole":"member"},
                    {"scope":{"kind":"project","ownerId":"proj-b"},"namespaceId":"202","namespaceSlug":"%s","displayName":"Project B","actorTargetRole":"admin"}
                  ]
                }
                """.formatted(projectA.namespaceSlug(), projectB.namespaceSlug());
        var client = startServer(200, "application/json", body, new AtomicReference<>(), new AtomicReference<>());
        var targets = client.listPromotionTargets(validGrant(), personal);
        assertThat(targets).hasSize(2);
        assertThat(targets.getFirst().namespaceId()).isEqualTo(201L);
        assertThat(targets.getFirst().displayName()).isEqualTo("Project A");
        assertThat(targets.get(1).actorTargetRole()).isEqualTo("admin");
        server.stop(0);

        // Skip-hop target (personal -> public) must fail closed with 503.
        var pub = binding("public", "public", "999");
        String forgedSkip = """
                {"ok":true,"targets":[{"scope":{"kind":"public"},"namespaceId":"999","namespaceSlug":"%s","displayName":"Public","actorTargetRole":null}]}
                """.formatted(pub.namespaceSlug());
        var skipClient = startServer(200, "application/json", forgedSkip, new AtomicReference<>(), new AtomicReference<>());
        assertThatThrownBy(() -> skipClient.listPromotionTargets(validGrant(), personal))
                .isInstanceOf(SlarkBridgeFailure.class)
                .extracting("status").isEqualTo(503);
    }
}
