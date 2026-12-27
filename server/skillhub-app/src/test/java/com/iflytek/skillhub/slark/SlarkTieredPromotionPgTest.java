package com.iflytek.skillhub.slark;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.iflytek.skillhub.domain.governance.GovernanceNotificationService;
import com.iflytek.skillhub.domain.namespace.*;
import com.iflytek.skillhub.domain.review.*;
import com.iflytek.skillhub.domain.security.*;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.skill.*;
import com.iflytek.skillhub.domain.user.UserAccount;
import com.iflytek.skillhub.service.PromotionPortalAppService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * REQ-20261227-0022 PR-2: Real PG16 + Flyway V71 tests for strict single-hop tiered promotion,
 * multi-target personal lineage, SAFE scan gate, Copy-on-Promote provenance, and tiered queues.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        PromotionMutationGuard.class,
        ReviewPermissionChecker.class,
        PromotionService.class,
        PromotionPortalAppService.class,
        SlarkTieredPromotionPgTest.Config.class
})
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class SlarkTieredPromotionPgTest {
    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.flyway.enabled", () -> true);
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @TestConfiguration
    static class Config {
        @Bean Clock clock() { return Clock.systemUTC(); }
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
    }

    @MockBean SlarkAssetAuthorization slarkAuth;
    @MockBean SlarkNamespaceBindingRepository slarkBindings;
    @MockBean GovernanceNotificationService notifications;
    @MockBean com.iflytek.skillhub.repository.GovernanceQueryRepository governanceQueries;
    @MockBean com.iflytek.skillhub.auth.rbac.RbacService rbac;
    @MockBean com.iflytek.skillhub.domain.audit.AuditLogService audits;
    @MockBean com.iflytek.skillhub.observability.RequestIdAccessor requestIdAccessor;

    @Autowired PromotionService promotionService;
    @Autowired PromotionPortalAppService portalAppService;
    @Autowired PromotionRequestRepository promotionRepo;
    @Autowired SkillRepository skillRepo;
    @Autowired SkillVersionRepository versionRepo;
    @Autowired SecurityAuditRepository securityAuditRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @PersistenceContext EntityManager em;

    long personalNsId, projectANsId, projectBNsId, orgNsId, publicNsId, nativeNsId;
    long personalSkillId, personalV1Id, personalV2Id;

    @BeforeEach
    void seed() {
        reset(slarkAuth, slarkBindings, governanceQueries, rbac);
        jdbc.execute("TRUNCATE user_account, namespace, security_audit CASCADE");
        tx.executeWithoutResult(s -> {
            em.persist(new UserAccount("alice", "Alice", null, null));
            em.persist(new UserAccount("proj-admin", "Project Admin", null, null));
            em.persist(new UserAccount("org-admin", "Org Admin", null, null));
            em.persist(new UserAccount("plat-admin", "Platform Admin", null, null));

            personalNsId = createNamespace("slark-personal-alice", NamespaceType.TEAM);
            projectANsId = createNamespace("slark-project-a", NamespaceType.TEAM);
            projectBNsId = createNamespace("slark-project-b", NamespaceType.TEAM);
            orgNsId = createNamespace("slark-org-1", NamespaceType.TEAM);
            publicNsId = createNamespace("slark-public", NamespaceType.GLOBAL);
            nativeNsId = createNamespace("native-team", NamespaceType.TEAM);

            var skill = new Skill(personalNsId, "deploy-helper", "alice", SkillVisibility.PRIVATE);
            skill.setDisplayName("Deploy Helper");
            skill.setSummary("Automates deployments");
            em.persist(skill);
            em.flush();
            personalSkillId = skill.getId();

            var v1 = new SkillVersion(personalSkillId, "1.0.0", "alice");
            v1.setStatus(SkillVersionStatus.UPLOADED);
            v1.setDownloadReady(true);
            v1.setBundleReady(true);
            em.persist(v1);
            em.flush();
            personalV1Id = v1.getId();
            skill.setLatestVersionId(personalV1Id);

            var v2 = new SkillVersion(personalSkillId, "2.0.0", "alice");
            v2.setStatus(SkillVersionStatus.UPLOADED);
            v2.setDownloadReady(true);
            v2.setBundleReady(true);
            em.persist(v2);
            em.flush();
            personalV2Id = v2.getId();

            var file1 = new SkillFile(personalV1Id, "SKILL.md", 128L, "text/markdown", "a".repeat(64), "obj/v1");
            var file2 = new SkillFile(personalV2Id, "SKILL.md", 256L, "text/markdown", "b".repeat(64), "obj/v2");
            em.persist(file1);
            em.persist(file2);

            addSafeAudit(personalV1Id, "task-v1");
            addSafeAudit(personalV2Id, "task-v2");
        });

        stubBound(personalNsId, "personal", "alice", "slark-personal-alice");
        stubBound(projectANsId, "project", "proj-a", "slark-project-a");
        stubBound(projectBNsId, "project", "proj-b", "slark-project-b");
        stubBound(orgNsId, "organization", "org-1", "slark-org-1");
        stubBound(publicNsId, "public", "public", "slark-public");
        when(slarkBindings.isBound(nativeNsId)).thenReturn(false);
        when(slarkBindings.findByNamespaceId(nativeNsId)).thenReturn(Optional.empty());
        when(rbac.getUserRoleCodes(anyString())).thenReturn(Set.of());
        when(governanceQueries.getPromotionResponses(anyList())).thenAnswer(inv -> {
            List<PromotionRequest> items = inv.getArgument(0);
            return items.stream().map(r -> new com.iflytek.skillhub.dto.PromotionResponseDto(
                    r.getId(), r.getSourceSkillId(), "Deploy Helper", "Automates deployments",
                    "src", "deploy-helper", "1.0.0", 1, 128L, 0L, 0, "tgt", r.getTargetSkillId(),
                    r.getStatus().name(), r.getSubmittedBy(), null, r.getReviewedBy(), null,
                    r.getReviewComment(), r.getSubmittedAt(), r.getReviewedAt(),
                    r.getRequestKind().name(), null, r.getTargetVersionId(),
                    r.getSourceScopeKind(), r.getTargetScopeKind(), "1.0.0")).toList();
        });
    }

    private long createNamespace(String slug, NamespaceType type) {
        var ns = new Namespace(slug, slug, "alice");
        ns.setType(type);
        ns.setStatus(NamespaceStatus.ACTIVE);
        em.persist(ns);
        em.flush();
        return ns.getId();
    }

    private void addSafeAudit(long versionId, String taskId) {
        var audit = new SecurityAudit(versionId, ScannerType.SKILL_SCANNER, taskId);
        audit.setScanId("scan-" + taskId);
        audit.setVerdict(SecurityVerdict.SAFE);
        audit.setIsSafe(true);
        audit.setScannedAt(Instant.now());
        em.persist(audit);
    }

    private void stubBound(long nsId, String kind, String ownerId, String slug) {
        when(slarkBindings.isBound(nsId)).thenReturn(true);
        when(slarkBindings.findByNamespaceId(nsId)).thenReturn(Optional.of(
                new SlarkNamespaceBinding("registry", kind, ownerId, Long.toString(nsId), slug, "ACTIVE")));
    }

    private void allowHop(SlarkAssetAuthorization.PromotionAction action, long src, long tgt,
                          String actor, String hop, String srcKind, String tgtKind) {
        when(slarkAuth.checkPromotion(action, src, tgt, actor)).thenReturn(Optional.of(
                new SlarkAssetAuthorization.PromotionCheckResult(hop, srcKind, tgtKind, true)));
    }

    @Test
    void supportsFullThreeHopTieredPromotionChainWithCopyOnPromoteProvenance() {
        // Hop 1: personal (UPLOADED + SAFE) -> project A (NAMESPACE_ONLY)
        allowHop(SlarkAssetAuthorization.PromotionAction.SUBMIT, personalNsId, projectANsId,
                "alice", "personal_to_project", "personal", "project");
        allowHop(SlarkAssetAuthorization.PromotionAction.REVIEW, personalNsId, projectANsId,
                "proj-admin", "personal_to_project", "personal", "project");

        var p1 = promotionService.submitPromotion(personalSkillId, personalV1Id, projectANsId, "alice", Map.of(), Set.of());
        assertThat(p1.getSourceNamespaceId()).isEqualTo(personalNsId);
        assertThat(p1.getSourceScopeKind()).isEqualTo("personal");
        assertThat(p1.getTargetScopeKind()).isEqualTo("project");

        var p1Approved = promotionService.approvePromotion(p1.getId(), "proj-admin", "LGTM", Set.of(), Set.of());
        Skill projectSkill = skillRepo.findById(p1Approved.getTargetSkillId()).orElseThrow();
        SkillVersion projectV1 = versionRepo.findById(p1Approved.getTargetVersionId()).orElseThrow();
        assertThat(projectSkill.getVisibility()).isEqualTo(SkillVisibility.NAMESPACE_ONLY);
        assertThat(projectV1.getStatus()).isEqualTo(SkillVersionStatus.PUBLISHED);
        assertThat(projectV1.getPromotedFromSkillId()).isEqualTo(personalSkillId);
        assertThat(projectV1.getPromotedFromVersionId()).isEqualTo(personalV1Id);
        assertThat(projectV1.getPromotedFromScopeKind()).isEqualTo("personal");
        assertThat(projectV1.getPromotedByRequestId()).isEqualTo(p1.getId());
        assertThat(securityAuditRepo.findLatestActiveByVersionIdAndScannerType(projectV1.getId(), ScannerType.SKILL_SCANNER))
                .isPresent().get().extracting(SecurityAudit::getVerdict).isEqualTo(SecurityVerdict.SAFE);

        // Hop 2: project A -> organization (NAMESPACE_ONLY)
        allowHop(SlarkAssetAuthorization.PromotionAction.SUBMIT, projectANsId, orgNsId,
                "proj-admin", "project_to_organization", "project", "organization");
        allowHop(SlarkAssetAuthorization.PromotionAction.REVIEW, projectANsId, orgNsId,
                "org-admin", "project_to_organization", "project", "organization");

        var p2 = promotionService.submitPromotion(projectSkill.getId(), projectV1.getId(), orgNsId, "proj-admin", Map.of(), Set.of());
        var p2Approved = promotionService.approvePromotion(p2.getId(), "org-admin", "Org approved", Set.of(), Set.of());
        Skill orgSkill = skillRepo.findById(p2Approved.getTargetSkillId()).orElseThrow();
        SkillVersion orgV1 = versionRepo.findById(p2Approved.getTargetVersionId()).orElseThrow();
        assertThat(orgSkill.getVisibility()).isEqualTo(SkillVisibility.NAMESPACE_ONLY);
        assertThat(orgV1.getPromotedFromSkillId()).isEqualTo(projectSkill.getId());
        assertThat(orgV1.getPromotedFromVersionId()).isEqualTo(projectV1.getId());
        assertThat(orgV1.getPromotedFromScopeKind()).isEqualTo("project");

        // Hop 3: organization -> public (PUBLIC)
        allowHop(SlarkAssetAuthorization.PromotionAction.SUBMIT, orgNsId, publicNsId,
                "org-admin", "organization_to_public", "organization", "public");
        allowHop(SlarkAssetAuthorization.PromotionAction.REVIEW, orgNsId, publicNsId,
                "plat-admin", "organization_to_public", "organization", "public");

        var p3 = promotionService.submitPromotion(orgSkill.getId(), orgV1.getId(), publicNsId, "org-admin", Map.of(), Set.of());
        var p3Approved = promotionService.approvePromotion(p3.getId(), "plat-admin", "Public launch", Set.of(), Set.of());
        Skill publicSkill = skillRepo.findById(p3Approved.getTargetSkillId()).orElseThrow();
        SkillVersion publicV1 = versionRepo.findById(p3Approved.getTargetVersionId()).orElseThrow();
        assertThat(publicSkill.getVisibility()).isEqualTo(SkillVisibility.PUBLIC);
        assertThat(publicV1.getPromotedFromSkillId()).isEqualTo(orgSkill.getId());
        assertThat(publicV1.getPromotedFromVersionId()).isEqualTo(orgV1.getId());
        assertThat(publicV1.getPromotedFromScopeKind()).isEqualTo("organization");
    }

    @Test
    void allowsSamePersonalSkillToPromoteIndependentlyToMultipleProjectsAndUpgrade() {
        allowHop(SlarkAssetAuthorization.PromotionAction.SUBMIT, personalNsId, projectANsId,
                "alice", "personal_to_project", "personal", "project");
        allowHop(SlarkAssetAuthorization.PromotionAction.SUBMIT, personalNsId, projectBNsId,
                "alice", "personal_to_project", "personal", "project");
        allowHop(SlarkAssetAuthorization.PromotionAction.REVIEW, personalNsId, projectANsId,
                "proj-admin", "personal_to_project", "personal", "project");
        allowHop(SlarkAssetAuthorization.PromotionAction.REVIEW, personalNsId, projectBNsId,
                "proj-admin", "personal_to_project", "personal", "project");

        // Concurrent pending promotions to Project A and Project B do not block each other (V71 index).
        var reqA = promotionService.submitPromotion(personalSkillId, personalV1Id, projectANsId, "alice", Map.of(), Set.of());
        var reqB = promotionService.submitPromotion(personalSkillId, personalV1Id, projectBNsId, "alice", Map.of(), Set.of());
        assertThat(reqA.getId()).isNotEqualTo(reqB.getId());

        // Duplicate pending to SAME target Project A is still rejected.
        assertThatThrownBy(() -> promotionService.submitPromotion(personalSkillId, personalV2Id, projectANsId, "alice", Map.of(), Set.of()))
                .isInstanceOf(DomainBadRequestException.class);

        // Approve both, then submit UPDATE v2.0.0 to Project A only while Project B stays at v1.0.0.
        var approvedA = promotionService.approvePromotion(reqA.getId(), "proj-admin", "ok A", Set.of(), Set.of());
        var approvedB = promotionService.approvePromotion(reqB.getId(), "proj-admin", "ok B", Set.of(), Set.of());
        assertThat(approvedA.getTargetSkillId()).isNotEqualTo(approvedB.getTargetSkillId());

        var updateA = promotionService.submitPromotion(personalSkillId, personalV2Id, projectANsId, "alice", Map.of(), Set.of());
        assertThat(updateA.getRequestKind()).isEqualTo(PromotionRequestKind.UPDATE);
        assertThat(updateA.getTargetSkillId()).isEqualTo(approvedA.getTargetSkillId());

        // Verify getSourceTargets reflects Project A = PENDING, Project B = UPDATE (v1.0.0).
        when(slarkAuth.listPromotionTargets(personalNsId, "alice")).thenReturn(Optional.of(List.of(
                new SlarkAssetAuthorization.PromotionTargetOption("project", "proj-a", projectANsId, "slark-project-a", "Project A", "member"),
                new SlarkAssetAuthorization.PromotionTargetOption("project", "proj-b", projectBNsId, "slark-project-b", "Project B", "member")
        )));
        var targets = promotionService.getSourceTargets(personalSkillId, "alice");
        assertThat(targets.sourceScopeKind()).isEqualTo("personal");
        assertThat(targets.targets()).hasSize(2);
        assertThat(targets.targets().get(0).state()).isEqualTo("PENDING");
        assertThat(targets.targets().get(0).pendingPromotionId()).isEqualTo(updateA.getId());
        assertThat(targets.targets().get(1).state()).isEqualTo("UPDATE");
        assertThat(targets.targets().get(1).currentTargetVersion()).isEqualTo("1.0.0");

        // Verify tiered review queue & mine=true query without native SKILL_ADMIN/SUPER_ADMIN roles.
        when(slarkAuth.can(SlarkAssetAuthorization.Operation.REVIEW, projectANsId, null, "proj-admin"))
                .thenReturn(Optional.of(true));
        var projAPending = portalAppService.listPromotions("PENDING", projectANsId, false, 0, 20, null, null, "proj-admin");
        assertThat(projAPending.total()).isEqualTo(1);
        assertThat(projAPending.items().getFirst().id()).isEqualTo(updateA.getId());

        var myApproved = portalAppService.listPromotions("APPROVED", null, true, 0, 20, null, null, "alice");
        assertThat(myApproved.total()).isEqualTo(2);
    }

    @Test
    void enforcesSafeScanGateAndRejectsMixedBoundNativePromotion() {
        allowHop(SlarkAssetAuthorization.PromotionAction.SUBMIT, personalNsId, projectANsId,
                "alice", "personal_to_project", "personal", "project");
        // Mark v1 scan as DANGEROUS -> must reject promotion submit.
        jdbc.update("UPDATE security_audit SET verdict='DANGEROUS', is_safe=false WHERE skill_version_id=?", personalV1Id);
        assertThatThrownBy(() -> promotionService.submitPromotion(personalSkillId, personalV1Id, projectANsId, "alice", Map.of(), Set.of()))
                .isInstanceOf(DomainBadRequestException.class);

        // Mixed bound personal -> native namespace must be denied (403).
        assertThatThrownBy(() -> promotionService.submitPromotion(personalSkillId, personalV2Id, nativeNsId, "alice", Map.of(), Set.of()))
                .isInstanceOf(DomainForbiddenException.class);
    }

    @Test
    void concurrentSubmissionsToSameTargetCreateOnlyOnePendingRequest() throws Exception {
        allowHop(SlarkAssetAuthorization.PromotionAction.SUBMIT, personalNsId, projectANsId,
                "alice", "personal_to_project", "personal", "project");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> task = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    promotionService.submitPromotion(personalSkillId, personalV1Id, projectANsId, "alice", Map.of(), Set.of());
                    return true;
                } catch (DomainBadRequestException | org.springframework.dao.DataIntegrityViolationException ex) {
                    return false;
                }
            };
            var f1 = pool.submit(task);
            var f2 = pool.submit(task);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            int wins = (f1.get(10, TimeUnit.SECONDS) ? 1 : 0) + (f2.get(10, TimeUnit.SECONDS) ? 1 : 0);
            assertThat(wins).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM promotion_request WHERE source_skill_id=? AND target_namespace_id=? AND status='PENDING'",
                Integer.class, personalSkillId, projectANsId)).isEqualTo(1);
    }
}
