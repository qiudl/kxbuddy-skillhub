package com.iflytek.skillhub.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceTransitionResult;
import com.iflytek.skillhub.service.SlarkNamespaceProvisionService;
import io.swagger.v3.oas.annotations.Hidden;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Internal operated-instance controlled activation/deactivation channel backed by V70 slark_transition_namespace. */
@Hidden
@RestController
@ConditionalOnProperty(
        prefix = "skillhub.auth.slark",
        name = {"enabled", "provisioning-enabled", "controlled-activation-enabled"},
        havingValue = "true")
public class SlarkNamespaceTransitionController {
    private static final Set<String> REQUIRED_FIELDS = Set.of(
            "scope", "namespaceId", "namespaceSlug", "expectedRevision", "targetState", "requestId", "reason");
    private final SlarkNamespaceProvisionService service;
    private final ObjectMapper json;

    public SlarkNamespaceTransitionController(SlarkNamespaceProvisionService service, ObjectMapper json) {
        this.service = service;
        this.json = json.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = "/api/v1/internal/slark/namespaces/transition", consumes = "application/json")
    public SlarkNamespaceTransitionResult transition(@RequestBody byte[] body) throws IOException {
        JsonNode input = json.readTree(body);
        requireFields(input, REQUIRED_FIELDS);

        JsonNode scope = input.get("scope");
        if (scope == null || !scope.path("kind").isTextual()) throw new IllegalArgumentException();
        String kind = scope.get("kind").asText();
        requireFields(scope, kind.equals("public") ? Set.of("kind") : Set.of("kind", "ownerId"));
        if (!kind.equals("public") && !scope.path("ownerId").isTextual()) throw new IllegalArgumentException();
        String ownerId = kind.equals("public") ? "public" : scope.get("ownerId").asText();

        JsonNode nsIdNode = input.get("namespaceId");
        if (nsIdNode == null || !nsIdNode.isTextual() || !nsIdNode.asText().matches("[1-9][0-9]*")) {
            throw new IllegalArgumentException();
        }
        long namespaceId;
        try {
            namespaceId = Long.parseLong(nsIdNode.asText());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException();
        }

        JsonNode slugNode = input.get("namespaceSlug");
        if (slugNode == null || !slugNode.isTextual()) throw new IllegalArgumentException();
        String namespaceSlug = slugNode.asText();

        JsonNode revNode = input.get("expectedRevision");
        if (revNode == null || !revNode.isIntegralNumber() || !revNode.canConvertToLong()) {
            throw new IllegalArgumentException();
        }
        long expectedRevision = revNode.longValue();
        if (expectedRevision < 0) throw new IllegalArgumentException();

        JsonNode targetStateNode = input.get("targetState");
        if (targetStateNode == null || !targetStateNode.isTextual()) throw new IllegalArgumentException();
        String targetState = targetStateNode.asText();

        JsonNode requestIdNode = input.get("requestId");
        if (requestIdNode == null || !requestIdNode.isTextual()) throw new IllegalArgumentException();
        UUID requestId = parseStrictUuidV4(requestIdNode.asText());

        JsonNode reasonNode = input.get("reason");
        if (reasonNode == null || !reasonNode.isTextual()) throw new IllegalArgumentException();
        String reason = reasonNode.asText();

        return service.transition(kind, ownerId, namespaceId, namespaceSlug, expectedRevision, targetState, requestId, reason);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> failure(Exception failure) {
        if (failure instanceof IllegalArgumentException
                || failure instanceof JsonProcessingException
                || failure instanceof HttpMessageNotReadableException) {
            return ResponseEntity.status(400).header("Cache-Control", "no-store")
                    .body(Map.of("error", "INVALID_REQUEST"));
        }
        if (failure instanceof NoSuchElementException) {
            return ResponseEntity.status(404).header("Cache-Control", "no-store")
                    .body(Map.of("error", "NAMESPACE_NOT_FOUND"));
        }
        if (failure instanceof DataIntegrityViolationException) {
            return ResponseEntity.status(409).header("Cache-Control", "no-store")
                    .body(Map.of("error", "TRANSITION_CONFLICT"));
        }
        return ResponseEntity.status(503).header("Cache-Control", "no-store")
                .body(Map.of("error", "SLARK_UNAVAILABLE"));
    }

    private static UUID parseStrictUuidV4(String raw) {
        if (raw == null || !raw.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$")) {
            throw new IllegalArgumentException();
        }
        return UUID.fromString(raw);
    }

    private static void requireFields(JsonNode object, Set<String> expected) {
        if (object == null || !object.isObject()) throw new IllegalArgumentException();
        var fields = new HashSet<String>();
        object.fieldNames().forEachRemaining(fields::add);
        if (!fields.equals(expected)) throw new IllegalArgumentException();
    }
}
