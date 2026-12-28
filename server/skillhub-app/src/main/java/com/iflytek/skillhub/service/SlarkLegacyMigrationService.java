package com.iflytek.skillhub.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.auth.slark.SlarkNamespaceProvisionSettings;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillFile;
import com.iflytek.skillhub.domain.skill.SkillFileRepository;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillVersion;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVersionStatus;
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import com.iflytek.skillhub.storage.ObjectStorageService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * REQ-20261227-0024 (SkillHub Phase 3 / PR-1):
 * Idempotently imports legacy KXBuddy workspace skills into their project's bound SkillHub namespace
 * as published v1.0.0 packages, keyed by (namespace_id, legacy_skill_id).
 */
@Service
@ConditionalOnProperty(prefix = "skillhub.auth.slark", name = {"enabled", "provisioning-enabled"}, havingValue = "true")
public class SlarkLegacyMigrationService {
    private static final String MIGRATION_OWNER_ID = "slark-legacy-migration";
    private static final int MAX_ZIP_ENTRIES = 64;
    private static final int MAX_SKILL_MD_BYTES = 2 * 1024 * 1024;

    public record ImportRequest(
            String projectId,
            String legacySkillId,
            String slug,
            String displayName,
            String description,
            String category,
            String version,
            String archiveBase64,
            String archiveSha256,
            String actorUserId) {}

    public record ImportResult(
            boolean alreadyMigrated,
            String registryId,
            String namespaceId,
            String namespaceSlug,
            String skillId,
            String versionId,
            String slug,
            String version,
            String archiveSha256) {}

    private final SlarkNamespaceProvisionService provisionService;
    private final SlarkNamespaceProvisionSettings settings;
    private final SkillRepository skillRepository;
    private final SkillVersionRepository skillVersionRepository;
    private final SkillFileRepository skillFileRepository;
    private final ObjectStorageService objectStorageService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public SlarkLegacyMigrationService(
            SlarkNamespaceProvisionService provisionService,
            SlarkNamespaceProvisionSettings settings,
            SkillRepository skillRepository,
            SkillVersionRepository skillVersionRepository,
            SkillFileRepository skillFileRepository,
            ObjectStorageService objectStorageService,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper) {
        this.provisionService = provisionService;
        this.settings = settings;
        this.skillRepository = skillRepository;
        this.skillVersionRepository = skillVersionRepository;
        this.skillFileRepository = skillFileRepository;
        this.objectStorageService = objectStorageService;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public ImportResult importLegacySkill(ImportRequest req) {
        validateRequest(req);
        byte[] archiveBytes = decodeAndVerifyArchive(req.archiveBase64(), req.archiveSha256());
        byte[] skillMdBytes = extractSkillMarkdownFromZip(archiveBytes);
        String skillMdSha256 = sha256Hex(skillMdBytes);

        // 1. Ensure project namespace is provisioned and ACTIVE
        SlarkNamespaceBinding binding = provisionService.provision("project", req.projectId());
        long namespaceId = Long.parseLong(binding.namespaceId());
        if (!"ACTIVE".equals(binding.provisionState()) && settings.controlledActivationEnabled()) {
            Long revision = jdbcTemplate.query(
                    "SELECT revision FROM public.slark_namespace_binding WHERE namespace_id = ?",
                    rs -> rs.next() ? rs.getLong(1) : 0L,
                    namespaceId);
            provisionService.transition(
                    "project",
                    req.projectId(),
                    namespaceId,
                    binding.namespaceSlug(),
                    revision == null ? 0L : revision,
                    "ACTIVE",
                    UUID.randomUUID(),
                    "slark_legacy_skill_migration");
        }

        // 2. Idempotency check by (namespace_id, legacy_skill_id)
        Optional<ImportResult> existing = findExistingMigration(namespaceId, binding.namespaceSlug(), req.legacySkillId());
        if (existing.isPresent()) {
            return existing.get();
        }

        // 3. Ensure system migration user_account exists for skill.owner_id / created_by FK
        jdbcTemplate.update(
                """
                INSERT INTO public.user_account (id, display_name, status)
                VALUES (?, 'KXBuddy Legacy Migration', 'ACTIVE')
                ON CONFLICT (id) DO NOTHING
                """,
                MIGRATION_OWNER_ID);

        // 4. Resolve deterministic unique slug within project namespace
        String resolvedSlug = resolveUniqueSlug(namespaceId, req.slug(), req.legacySkillId());
        String slarkActor = (req.actorUserId() != null && !req.actorUserId().isBlank())
                ? req.actorUserId().trim()
                : MIGRATION_OWNER_ID;
        String versionText = (req.version() != null && !req.version().isBlank()) ? req.version().trim() : "1.0.0";
        String displayName = truncate(req.displayName().trim(), 200);
        String description = req.description() == null ? "" : req.description().trim();
        String category = (req.category() == null || req.category().isBlank()) ? "other" : req.category().trim();

        // 5. Create Skill + SkillVersion (PUBLISHED) using guaranteed local system user_account FK
        Skill skill = new Skill(namespaceId, resolvedSlug, MIGRATION_OWNER_ID, SkillVisibility.NAMESPACE_ONLY);
        skill.setDisplayName(displayName);
        skill.setSummary(description);
        skill.setCreatedBy(MIGRATION_OWNER_ID);
        skill.setUpdatedBy(MIGRATION_OWNER_ID);
        skill = skillRepository.save(skill);
        skillRepository.flush();

        SkillVersion version = new SkillVersion(skill.getId(), versionText, MIGRATION_OWNER_ID);
        version.setStatus(SkillVersionStatus.PUBLISHED);
        version.setPublishedAt(Instant.now(Clock.systemUTC()));
        version.setRequestedVisibility(SkillVisibility.NAMESPACE_ONLY);
        version.setChangelog("Migrated automatically from legacy KXBuddy workspace skill " + req.legacySkillId());
        version.setParsedMetadataJson(serializeJson(buildParsedMetadata(
                displayName, description, versionText, category, req.legacySkillId(), slarkActor)));
        version.setManifestJson(serializeJson(Map.of(
                "files", List.of(Map.of(
                        "path", "SKILL.md",
                        "size", skillMdBytes.length,
                        "sha256", skillMdSha256,
                        "contentType", "text/markdown; charset=utf-8")))));
        version.setFileCount(1);
        version.setTotalSize((long) skillMdBytes.length);
        version.setBundleReady(true);
        version.setDownloadReady(true);
        version = skillVersionRepository.save(version);
        skillVersionRepository.flush();

        // 5. Persist SKILL.md and bundle.zip to ObjectStorageService
        String fileKey = String.format("skills/%d/%d/SKILL.md", skill.getId(), version.getId());
        String bundleKey = String.format("packages/%d/%d/bundle.zip", skill.getId(), version.getId());
        objectStorageService.putObject(
                fileKey,
                new ByteArrayInputStream(skillMdBytes),
                skillMdBytes.length,
                "text/markdown; charset=utf-8");
        objectStorageService.putObject(
                bundleKey,
                new ByteArrayInputStream(archiveBytes),
                archiveBytes.length,
                "application/zip");

        SkillFile skillFile = new SkillFile(
                version.getId(),
                "SKILL.md",
                (long) skillMdBytes.length,
                "text/markdown; charset=utf-8",
                skillMdSha256,
                fileKey);
        skillFileRepository.save(skillFile);

        skill.setLatestVersionId(version.getId());
        skillRepository.save(skill);

        // 6. Record idempotency ledger entry
        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO public.slark_legacy_skill_migration
                        (namespace_id, project_id, legacy_skill_id, skill_id, skill_version_id, slug, version, archive_sha256)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    namespaceId,
                    req.projectId(),
                    req.legacySkillId(),
                    skill.getId(),
                    version.getId(),
                    resolvedSlug,
                    versionText,
                    req.archiveSha256().toLowerCase(Locale.ROOT));
        } catch (DataIntegrityViolationException race) {
            Optional<ImportResult> raced = findExistingMigration(namespaceId, binding.namespaceSlug(), req.legacySkillId());
            if (raced.isPresent()) {
                return raced.get();
            }
            throw race;
        }

        return new ImportResult(
                false,
                binding.registryId(),
                binding.namespaceId(),
                binding.namespaceSlug(),
                String.valueOf(skill.getId()),
                String.valueOf(version.getId()),
                resolvedSlug,
                versionText,
                req.archiveSha256().toLowerCase(Locale.ROOT));
    }

    private Optional<ImportResult> findExistingMigration(long namespaceId, String namespaceSlug, String legacySkillId) {
        List<ImportResult> rows = jdbcTemplate.query(
                """
                SELECT skill_id, skill_version_id, slug, version, archive_sha256
                  FROM public.slark_legacy_skill_migration
                 WHERE namespace_id = ? AND legacy_skill_id = ?
                 LIMIT 1
                """,
                (rs, rowNum) -> new ImportResult(
                        true,
                        settings.registryId(),
                        String.valueOf(namespaceId),
                        namespaceSlug,
                        String.valueOf(rs.getLong("skill_id")),
                        String.valueOf(rs.getLong("skill_version_id")),
                        rs.getString("slug"),
                        rs.getString("version"),
                        rs.getString("archive_sha256")),
                namespaceId,
                legacySkillId);
        return rows.stream().findFirst();
    }

    private String resolveUniqueSlug(long namespaceId, String requestedSlug, String legacySkillId) {
        String normalized = normalizeSlug(requestedSlug, legacySkillId);
        if (skillRepository.findByNamespaceIdAndSlug(namespaceId, normalized).isEmpty()) {
            return normalized;
        }
        String suffix = "-" + sha256Hex(legacySkillId.getBytes(StandardCharsets.UTF_8)).substring(0, 8);
        String base = normalized.length() > (100 - suffix.length())
                ? normalized.substring(0, 100 - suffix.length()).replaceAll("-+$", "")
                : normalized;
        if (base.isEmpty()) {
            base = "skill";
        }
        String candidate = base + suffix;
        if (skillRepository.findByNamespaceIdAndSlug(namespaceId, candidate).isEmpty()) {
            return candidate;
        }
        String fullSuffix = "-" + sha256Hex((legacySkillId + ":2").getBytes(StandardCharsets.UTF_8)).substring(0, 12);
        String base2 = normalized.length() > (100 - fullSuffix.length())
                ? normalized.substring(0, 100 - fullSuffix.length()).replaceAll("-+$", "")
                : normalized;
        return (base2.isEmpty() ? "skill" : base2) + fullSuffix;
    }

    static String normalizeSlug(String rawSlug, String legacySkillId) {
        String cleaned = rawSlug == null ? "" : rawSlug.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-+|-+$", "");
        if (cleaned.length() < 2) {
            cleaned = "legacy-" + sha256Hex(legacySkillId.getBytes(StandardCharsets.UTF_8)).substring(0, 10);
        }
        if (cleaned.length() > 100) {
            cleaned = cleaned.substring(0, 100).replaceAll("-+$", "");
        }
        return cleaned;
    }

    private static void validateRequest(ImportRequest req) {
        if (req == null) throw new IllegalArgumentException("Request required");
        requireSafeId(req.projectId(), "projectId");
        requireSafeId(req.legacySkillId(), "legacySkillId");
        if (req.displayName() == null || req.displayName().isBlank() || req.displayName().length() > 250) {
            throw new IllegalArgumentException("Invalid displayName");
        }
        if (req.slug() == null || req.slug().isBlank() || req.slug().length() > 120) {
            throw new IllegalArgumentException("Invalid slug");
        }
        if (req.version() != null && !req.version().matches("^[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?$")) {
            throw new IllegalArgumentException("Invalid semver version");
        }
        if (req.archiveBase64() == null || req.archiveBase64().isBlank()) {
            throw new IllegalArgumentException("archiveBase64 required");
        }
        if (req.archiveSha256() == null || !req.archiveSha256().matches("^[0-9a-fA-F]{64}$")) {
            throw new IllegalArgumentException("Invalid archiveSha256");
        }
    }

    private static void requireSafeId(String value, String field) {
        if (value == null || value.isEmpty() || value.length() > 200
                || !value.equals(value.trim()) || value.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }

    private static byte[] decodeAndVerifyArchive(String archiveBase64, String expectedSha256) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(archiveBase64);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid base64 archive", ex);
        }
        if (bytes.length == 0 || bytes.length > 3 * 1024 * 1024) {
            throw new IllegalArgumentException("Invalid archive size");
        }
        String actualSha = sha256Hex(bytes);
        if (!actualSha.equalsIgnoreCase(expectedSha256)) {
            throw new IllegalArgumentException("Archive SHA-256 mismatch");
        }
        return bytes;
    }

    private static byte[] extractSkillMarkdownFromZip(byte[] archiveBytes) {
        byte[] found = null;
        int entryCount = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(archiveBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw new IllegalArgumentException("Too many entries in archive");
                }
                String name = entry.getName();
                if (name == null || name.contains("..") || name.startsWith("/") || name.contains("\\")) {
                    throw new IllegalArgumentException("Unsafe zip entry path");
                }
                if (!entry.isDirectory() && ("SKILL.md".equals(name) || name.endsWith("/SKILL.md"))) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int read;
                    int total = 0;
                    while ((read = zis.read(buf)) != -1) {
                        total += read;
                        if (total > MAX_SKILL_MD_BYTES) {
                            throw new IllegalArgumentException("SKILL.md exceeds size limit");
                        }
                        baos.write(buf, 0, read);
                    }
                    found = baos.toByteArray();
                }
                zis.closeEntry();
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid zip archive", ex);
        }
        if (found == null || found.length == 0) {
            throw new IllegalArgumentException("Archive must contain non-empty SKILL.md");
        }
        return found;
    }

    private Map<String, Object> buildParsedMetadata(
            String displayName,
            String description,
            String version,
            String category,
            String legacySkillId,
            String slarkActorUserId) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", displayName);
        meta.put("description", description);
        meta.put("version", version);
        meta.put("category", category);
        meta.put("legacy_skill_id", legacySkillId);
        meta.put("migrated_by_slark_user_id", slarkActorUserId);
        meta.put("migrated_from", "kxbuddy_workspace_skills");
        return meta;
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
