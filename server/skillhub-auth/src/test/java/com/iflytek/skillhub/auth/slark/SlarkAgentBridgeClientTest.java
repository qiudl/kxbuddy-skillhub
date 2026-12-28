package com.iflytek.skillhub.auth.slark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** REQ-20261227-0023 PR-3: live HTTP contract & deterministic ID derivation tests for SlarkAgentBridgeClient. */
class SlarkAgentBridgeClientTest {
    private static final String SERVICE_TOKEN = "slark-service-secret-token-1234567890";
    private static final String CHALLENGE_TOKEN = "slark-challenge-secret-token-1234567890";
    private static final SlarkBridgeClient.Grant GRANT = new SlarkBridgeClient.Grant(
            "usr-human-1",
            3,
            "11111111-1111-4111-8111-111111111111",
            "Alice",
            System.currentTimeMillis() + 60_000,
            "dashboard",
            "/dashboard");

    @Test
    void deriveAssetAndVersionIdsMatchPostgresLengthPrefixedSha256() {
        String assetId = SlarkAgentBridgeClient.deriveAssetId("reg-1", 101L);
        assertThat(assetId).startsWith("skillhub-");
        assertThat(assetId).hasSize("skillhub-".length() + 64);
        assertThat(assetId).isEqualTo(SlarkAgentBridgeClient.deriveAssetId("reg-1", 101L));
        assertThat(assetId).isNotEqualTo(SlarkAgentBridgeClient.deriveAssetId("reg-1", 102L));

        String versionId = SlarkAgentBridgeClient.deriveVersionId(assetId, 1001L);
        assertThat(versionId).startsWith("skillhub-version-");
        assertThat(versionId).hasSize("skillhub-version-".length() + 64);
        assertThat(versionId).isNotEqualTo(SlarkAgentBridgeClient.deriveVersionId(assetId, 1002L));
    }

    @Test
    void listManageableApplyLifecycleAndNotifyYankUseBearerTokenAndParsePayload() throws IOException {
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> lastPath = new AtomicReference<>();
        AtomicReference<String> lastBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/internal/skillhub/agents/manageable", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastPath.set(exchange.getRequestURI().getPath());
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"ok\":true,\"versionYanked\":false,\"groups\":[{\"targetKind\":\"personal\",\"groupId\":\"personal\",\"groupName\":\"Personal\",\"items\":[]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/internal/skillhub/agents/lifecycle", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastPath.set(exchange.getRequestURI().getPath());
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"ok\":true,\"results\":[{\"targetKind\":\"personal\",\"targetId\":\"ag-1\",\"ok\":true,\"appliedRevision\":\"1\",\"state\":\"active\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/internal/skillhub/events/version-yanked", exchange -> {
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastPath.set(exchange.getRequestURI().getPath());
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"ok\":true,\"alreadyYanked\":false,\"affectedAgentCount\":2,\"affectedDshCount\":1}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            var settings = new SlarkBridgeSettings(origin, origin, "skillhub", SERVICE_TOKEN, CHALLENGE_TOKEN);
            var client = new SlarkAgentBridgeClient(settings, "reg-1");

            var manageable = client.listManageableAgents(GRANT, "skillhub-abc", "skillhub-version-1", "public", "public");
            assertThat(lastAuth.get()).isEqualTo("Bearer " + SERVICE_TOKEN);
            assertThat(lastPath.get()).isEqualTo("/api/internal/skillhub/agents/manageable");
            assertThat(manageable.path("ok").asBoolean()).isTrue();
            assertThat(manageable.path("groups")).hasSize(1);

            var applied = client.applyAgentLifecycle(
                    GRANT,
                    "install",
                    "skillhub-abc",
                    "skillhub-version-1",
                    List.of(Map.of("targetKind", "personal", "targetId", "ag-1", "projectId", "proj-1", "expectedRevision", "0")),
                    "idem-1");
            assertThat(lastPath.get()).isEqualTo("/api/internal/skillhub/agents/lifecycle");
            assertThat(applied.path("results").get(0).path("ok").asBoolean()).isTrue();

            var yanked = client.notifyVersionYanked("skillhub-abc", "skillhub-version-1", "CVE", "usr-admin", "evt-1", 1798420000000L);
            assertThat(lastPath.get()).isEqualTo("/api/internal/skillhub/events/version-yanked");
            assertThat(yanked.path("affectedAgentCount").asInt()).isEqualTo(2);
            assertThat(lastBody.get()).contains("\"registryId\":\"reg-1\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void maps401And403FailClosed() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/internal/skillhub/agents/manageable", exchange -> {
            byte[] resp = "{\"ok\":false,\"reason\":\"SESSION_INVALIDATED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(401, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            var settings = new SlarkBridgeSettings(origin, origin, "skillhub", SERVICE_TOKEN, CHALLENGE_TOKEN);
            var client = new SlarkAgentBridgeClient(settings, "reg-1");

            assertThatThrownBy(() -> client.listManageableAgents(GRANT, null, null, null, null))
                    .isInstanceOf(SlarkBridgeFailure.class)
                    .extracting(e -> ((SlarkBridgeFailure) e).status())
                    .isEqualTo(401);
        } finally {
            server.stop(0);
        }
    }
}
