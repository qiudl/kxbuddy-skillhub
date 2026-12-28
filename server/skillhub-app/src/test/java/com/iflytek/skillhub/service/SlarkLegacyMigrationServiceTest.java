package com.iflytek.skillhub.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.auth.slark.SlarkBridgeSettings;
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
import com.iflytek.skillhub.service.SlarkLegacyMigrationService.ImportRequest;
import com.iflytek.skillhub.service.SlarkLegacyMigrationService.ImportResult;
import com.iflytek.skillhub.storage.ObjectStorageService;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class SlarkLegacyMigrationServiceTest {
    private SlarkNamespaceProvisionService provisionService;
    private SlarkNamespaceProvisionSettings settings;
    private SkillRepository skillRepository;
    private SkillVersionRepository skillVersionRepository;
    private SkillFileRepository skillFileRepository;
    private ObjectStorageService objectStorageService;
    private JdbcTemplate jdbcTemplate;
    private SlarkLegacyMigrationService service;

    @BeforeEach
    void setUp() {
        provisionService = mock(SlarkNamespaceProvisionService.class);
        var bridge = new SlarkBridgeSettings("https://slark.example", "https://skills.example", "slark",
                "s".repeat(40), "c".repeat(40));
        settings = SlarkNamespaceProvisionSettings.from(
                bridge, "reg-test", "p".repeat(40), true, "a".repeat(40), "sha256:" + "b".repeat(64));
        skillRepository = mock(SkillRepository.class);
        skillVersionRepository = mock(SkillVersionRepository.class);
        skillFileRepository = mock(SkillFileRepository.class);
        objectStorageService = mock(ObjectStorageService.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        service = new SlarkLegacyMigrationService(
                provisionService,
                settings,
                skillRepository,
                skillVersionRepository,
                skillFileRepository,
                objectStorageService,
                jdbcTemplate,
                new ObjectMapper());
    }

    @Test
    void importsNewLegacySkillAndPublishesV1() throws Exception {
        byte[] zip = makeZip("SKILL.md", "---\nname: deploy-ops\nversion: 1.0.0\n---\n# Deploy Ops\n");
        String sha = sha256(zip);

        when(provisionService.provision("project", "proj-1"))
                .thenReturn(new SlarkNamespaceBinding("reg-test", "project", "proj-1", "42", "slark-p-1", "ACTIVE"));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(42L), eq("sk_legacy_1")))
                .thenReturn(List.of());
        when(skillRepository.findByNamespaceIdAndSlug(42L, "deploy-ops")).thenReturn(List.of());
        when(skillRepository.save(any(Skill.class))).thenAnswer(inv -> {
            Skill s = inv.getArgument(0);
            if (s.getId() == null) setField(s, "id", 101L);
            return s;
        });
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(inv -> {
            SkillVersion v = inv.getArgument(0);
            if (v.getId() == null) setField(v, "id", 202L);
            return v;
        });

        ImportResult res = service.importLegacySkill(new ImportRequest(
                "proj-1",
                "sk_legacy_1",
                "deploy-ops",
                "Deploy Ops",
                "Deployment checklist",
                "ops",
                "1.0.0",
                Base64.getEncoder().encodeToString(zip),
                sha,
                "user-1"));

        assertThat(res.alreadyMigrated()).isFalse();
        assertThat(res.namespaceId()).isEqualTo("42");
        assertThat(res.skillId()).isEqualTo("101");
        assertThat(res.versionId()).isEqualTo("202");
        assertThat(res.slug()).isEqualTo("deploy-ops");
        assertThat(res.version()).isEqualTo("1.0.0");
        assertThat(res.archiveSha256()).isEqualTo(sha);

        verify(jdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO public.user_account"),
                eq("slark-legacy-migration"));
        verify(objectStorageService).putObject(eq("skills/101/202/SKILL.md"), any(), anyLong(), eq("text/markdown; charset=utf-8"));
        verify(objectStorageService).putObject(eq("packages/101/202/bundle.zip"), any(), eq((long) zip.length), eq("application/zip"));
        verify(skillFileRepository).save(any(SkillFile.class));
        verify(jdbcTemplate).update(anyString(), eq(42L), eq("proj-1"), eq("sk_legacy_1"), eq(101L), eq(202L),
                eq("deploy-ops"), eq("1.0.0"), eq(sha));
    }

    @Test
    void returnsIdempotentResultWhenLegacySkillAlreadyMigrated() throws Exception {
        byte[] zip = makeZip("SKILL.md", "# Same skill\n");
        String sha = sha256(zip);

        when(provisionService.provision("project", "proj-1"))
                .thenReturn(new SlarkNamespaceBinding("reg-test", "project", "proj-1", "42", "slark-p-1", "ACTIVE"));
        ImportResult existing = new ImportResult(
                true, "reg-test", "42", "slark-p-1", "101", "202", "deploy-ops", "1.0.0", sha);
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(42L), eq("sk_legacy_1")))
                .thenReturn(List.of(existing));

        ImportResult res = service.importLegacySkill(new ImportRequest(
                "proj-1", "sk_legacy_1", "deploy-ops", "Deploy Ops", "desc", "ops", "1.0.0",
                Base64.getEncoder().encodeToString(zip), sha, "user-1"));

        assertThat(res.alreadyMigrated()).isTrue();
        assertThat(res.skillId()).isEqualTo("101");
        verify(skillRepository, never()).save(any());
        verify(objectStorageService, never()).putObject(anyString(), any(), anyLong(), anyString());
    }

    @Test
    void resolvesSlugCollisionDeterministically() throws Exception {
        byte[] zip = makeZip("SKILL.md", "# Collision skill\n");
        String sha = sha256(zip);

        when(provisionService.provision("project", "proj-1"))
                .thenReturn(new SlarkNamespaceBinding("reg-test", "project", "proj-1", "42", "slark-p-1", "ACTIVE"));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(42L), eq("sk_legacy_2")))
                .thenReturn(List.of());
        Skill existingSkill = new Skill(42L, "deploy-ops", "other", SkillVisibility.NAMESPACE_ONLY);
        when(skillRepository.findByNamespaceIdAndSlug(42L, "deploy-ops")).thenReturn(List.of(existingSkill));
        when(skillRepository.findByNamespaceIdAndSlug(eq(42L), org.mockito.ArgumentMatchers.startsWith("deploy-ops-")))
                .thenReturn(List.of());
        when(skillRepository.save(any(Skill.class))).thenAnswer(inv -> {
            Skill s = inv.getArgument(0);
            if (s.getId() == null) setField(s, "id", 105L);
            return s;
        });
        when(skillVersionRepository.save(any(SkillVersion.class))).thenAnswer(inv -> {
            SkillVersion v = inv.getArgument(0);
            if (v.getId() == null) setField(v, "id", 205L);
            assertThat(v.getStatus()).isEqualTo(SkillVersionStatus.PUBLISHED);
            return v;
        });

        ImportResult res = service.importLegacySkill(new ImportRequest(
                "proj-1", "sk_legacy_2", "deploy-ops", "Deploy Ops 2", "desc", "ops", "1.0.0",
                Base64.getEncoder().encodeToString(zip), sha, null));

        assertThat(res.slug()).startsWith("deploy-ops-");
        assertThat(res.slug()).hasSize("deploy-ops-".length() + 8);
        verify(skillRepository, times(2)).save(any(Skill.class));
    }

    @Test
    void rejectsShaMismatchAndMissingSkillMd() throws Exception {
        byte[] zip = makeZip("README.md", "# No skill md\n");
        String sha = sha256(zip);

        assertThatThrownBy(() -> service.importLegacySkill(new ImportRequest(
                "proj-1", "sk_1", "foo-skill", "Foo", "desc", "other", "1.0.0",
                Base64.getEncoder().encodeToString(zip), "0".repeat(64), null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SHA-256");

        assertThatThrownBy(() -> service.importLegacySkill(new ImportRequest(
                "proj-1", "sk_1", "foo-skill", "Foo", "desc", "other", "1.0.0",
                Base64.getEncoder().encodeToString(zip), sha, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SKILL.md");
    }

    private static byte[] makeZip(String entryName, String content) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
