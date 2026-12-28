package com.iflytek.skillhub.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.service.SlarkLegacyMigrationService;
import com.iflytek.skillhub.service.SlarkLegacyMigrationService.ImportRequest;
import com.iflytek.skillhub.service.SlarkLegacyMigrationService.ImportResult;
import io.swagger.v3.oas.annotations.Hidden;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-20261227-0024 (SkillHub Phase 3 / PR-1):
 * Internal operator-only endpoint for idempotent legacy KXBuddy workspace skill migration.
 * Protected by SlarkNamespaceProvisionConfiguration Bearer token chain.
 */
@Hidden
@RestController
@ConditionalOnProperty(prefix = "skillhub.auth.slark", name = {"enabled", "provisioning-enabled"}, havingValue = "true")
public class SlarkLegacyMigrationController {
    private static final Set<String> ALLOWED_FIELDS = Set.of(
            "projectId",
            "legacySkillId",
            "slug",
            "displayName",
            "description",
            "category",
            "version",
            "archiveBase64",
            "archiveSha256",
            "actorUserId");
    private static final Set<String> REQUIRED_FIELDS = Set.of(
            "projectId",
            "legacySkillId",
            "slug",
            "displayName",
            "archiveBase64",
            "archiveSha256");

    private final SlarkLegacyMigrationService service;
    private final ObjectMapper json;

    public SlarkLegacyMigrationController(SlarkLegacyMigrationService service, ObjectMapper json) {
        this.service = service;
        this.json = json.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = "/api/v1/internal/slark/migration/import-legacy-skill", consumes = "application/json")
    public ImportResult importLegacySkill(@RequestBody byte[] body) throws IOException {
        JsonNode input = json.readTree(body);
        if (input == null || !input.isObject()) {
            throw new IllegalArgumentException("JSON object required");
        }
        Set<String> fields = new HashSet<>();
        input.fieldNames().forEachRemaining(fields::add);
        if (!ALLOWED_FIELDS.containsAll(fields) || !fields.containsAll(REQUIRED_FIELDS)) {
            throw new IllegalArgumentException("Unexpected or missing fields");
        }
        ImportRequest req = new ImportRequest(
                requireText(input, "projectId"),
                requireText(input, "legacySkillId"),
                requireText(input, "slug"),
                requireText(input, "displayName"),
                optionalText(input, "description"),
                optionalText(input, "category"),
                optionalText(input, "version"),
                requireText(input, "archiveBase64"),
                requireText(input, "archiveSha256"),
                optionalText(input, "actorUserId"));
        return service.importLegacySkill(req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> failure(Exception failure) {
        if (failure instanceof IllegalArgumentException
                || failure instanceof JsonProcessingException
                || failure instanceof HttpMessageNotReadableException) {
            return ResponseEntity.status(400)
                    .header("Cache-Control", "no-store")
                    .body(Map.of("error", "INVALID_REQUEST"));
        }
        if (failure instanceof DataIntegrityViolationException) {
            return ResponseEntity.status(409)
                    .header("Cache-Control", "no-store")
                    .body(Map.of("error", "MIGRATION_CONFLICT"));
        }
        return ResponseEntity.status(503)
                .header("Cache-Control", "no-store")
                .body(Map.of("error", "SLARK_UNAVAILABLE"));
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isTextual()) {
            throw new IllegalArgumentException("Field must be string: " + field);
        }
        return child.asText();
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        if (!child.isTextual()) {
            throw new IllegalArgumentException("Field must be string or null: " + field);
        }
        return child.asText();
    }
}
