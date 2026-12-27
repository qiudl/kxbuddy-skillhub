package com.iflytek.skillhub.domain.review;

import com.iflytek.skillhub.domain.audit.AuditDetail;
import com.iflytek.skillhub.domain.event.PromotionApprovedEvent;
import com.iflytek.skillhub.domain.event.PromotionRejectedEvent;
import com.iflytek.skillhub.domain.event.PromotionSubmittedEvent;
import com.iflytek.skillhub.domain.event.SkillPublishedEvent;
import com.iflytek.skillhub.domain.governance.GovernanceNotificationService;
import com.iflytek.skillhub.domain.namespace.Namespace;
import com.iflytek.skillhub.domain.namespace.NamespaceMember;
import com.iflytek.skillhub.domain.namespace.NamespaceMemberRepository;
import com.iflytek.skillhub.domain.namespace.NamespaceRepository;
import com.iflytek.skillhub.domain.namespace.NamespaceRole;
import com.iflytek.skillhub.domain.namespace.NamespaceStatus;
import com.iflytek.skillhub.domain.namespace.NamespaceType;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.security.ScannerType;
import com.iflytek.skillhub.domain.security.SecurityAudit;
import com.iflytek.skillhub.domain.security.SecurityAuditRepository;
import com.iflytek.skillhub.domain.security.SecurityVerdict;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.*;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Handles promotion requests that copy approved skills into the global
 * namespace.
 *
 * <p>Promotion is intentionally modeled separately from normal review because
 * it creates or updates a distinct target skill lineage.
 */
@Service
public class PromotionService {

    private final PromotionRequestRepository promotionRequestRepository;
    private final SkillRepository skillRepository;
    private final SkillVersionRepository skillVersionRepository;
    private final SkillFileRepository skillFileRepository;
    private final NamespaceRepository namespaceRepository;
    private final NamespaceMemberRepository namespaceMemberRepository;
    private final ReviewPermissionChecker permissionChecker;
    private final ApplicationEventPublisher eventPublisher;
    private final GovernanceNotificationService governanceNotificationService;
    private final EntityManager entityManager;
    private final Clock clock;
    private final PromotionMutationGuard mutationGuard;
    private final SlarkNamespaceBindingRepository slarkBindings;
    private final SlarkAssetAuthorization slarkAuthorization;
    private final SecurityAuditRepository securityAuditRepository;

    public PromotionService(PromotionRequestRepository promotionRequestRepository,
                            SkillRepository skillRepository,
                            SkillVersionRepository skillVersionRepository,
                            SkillFileRepository skillFileRepository,
                            NamespaceRepository namespaceRepository,
                            NamespaceMemberRepository namespaceMemberRepository,
                            ReviewPermissionChecker permissionChecker,
                            ApplicationEventPublisher eventPublisher,
                            GovernanceNotificationService governanceNotificationService,
                            EntityManager entityManager,
                            Clock clock, PromotionMutationGuard mutationGuard) {
        this(promotionRequestRepository, skillRepository, skillVersionRepository, skillFileRepository,
                namespaceRepository, namespaceMemberRepository, permissionChecker, eventPublisher,
                governanceNotificationService, entityManager, clock, mutationGuard, null, null, null);
    }

    @Autowired
    public PromotionService(PromotionRequestRepository promotionRequestRepository,
                            SkillRepository skillRepository,
                            SkillVersionRepository skillVersionRepository,
                            SkillFileRepository skillFileRepository,
                            NamespaceRepository namespaceRepository,
                            NamespaceMemberRepository namespaceMemberRepository,
                            ReviewPermissionChecker permissionChecker,
                            ApplicationEventPublisher eventPublisher,
                            GovernanceNotificationService governanceNotificationService,
                            EntityManager entityManager,
                            Clock clock,
                            PromotionMutationGuard mutationGuard,
                            SlarkNamespaceBindingRepository slarkBindings,
                            SlarkAssetAuthorization slarkAuthorization,
                            SecurityAuditRepository securityAuditRepository) {
        this.promotionRequestRepository = promotionRequestRepository;
        this.skillRepository = skillRepository;
        this.skillVersionRepository = skillVersionRepository;
        this.skillFileRepository = skillFileRepository;
        this.namespaceRepository = namespaceRepository;
        this.namespaceMemberRepository = namespaceMemberRepository;
        this.permissionChecker = permissionChecker;
        this.eventPublisher = eventPublisher;
        this.governanceNotificationService = governanceNotificationService;
        this.entityManager = entityManager;
        this.clock = clock;
        this.mutationGuard = mutationGuard;
        this.slarkBindings = slarkBindings;
        this.slarkAuthorization = slarkAuthorization;
        this.securityAuditRepository = securityAuditRepository;
    }

    /**
     * Submits a promotion request for a published source version using both
     * namespace and platform roles for authorization.
     */
    @Transactional
    public PromotionRequest submitPromotion(Long sourceSkillId, Long sourceVersionId,
                                            Long targetNamespaceId, String userId,
                                            Map<Long, NamespaceRole> userNamespaceRoles,
                                            Set<String> platformRoles) {
        return submitPromotionInternal(sourceSkillId, sourceVersionId, targetNamespaceId,
                userId, userNamespaceRoles, platformRoles, false);
    }

    private PromotionRequest submitPromotionInternal(Long sourceSkillId, Long sourceVersionId,
                                            Long targetNamespaceId, String userId,
                                            Map<Long, NamespaceRole> userNamespaceRoles,
                                            Set<String> platformRoles, boolean legacyAuth) {
        Skill sourceSkill = skillRepository.findById(sourceSkillId)
                .orElseThrow(() -> new DomainNotFoundException("skill.not_found", sourceSkillId));

        SkillVersion sourceVersion = skillVersionRepository.findById(sourceVersionId)
                .orElseThrow(() -> new DomainNotFoundException("skill_version.not_found", sourceVersionId));

        if (!sourceVersion.getSkillId().equals(sourceSkillId)) {
            throw new DomainBadRequestException("promotion.version_skill_mismatch", sourceVersionId, sourceSkillId);
        }

        assertSkillActive(sourceSkill);

        Namespace sourceNamespace = namespaceRepository.findById(sourceSkill.getNamespaceId())
                .orElseThrow(() -> new DomainNotFoundException("namespace.not_found", sourceSkill.getNamespaceId()));
        assertNamespaceActive(sourceNamespace);

        boolean sourceBound = slarkBindings != null && slarkBindings.isBound(sourceNamespace.getId());
        if (!sourceBound) {
            if (sourceVersion.getStatus() != SkillVersionStatus.PUBLISHED) {
                throw new DomainBadRequestException("promotion.version_not_published", sourceVersionId);
            }
            boolean permitted = legacyAuth
                    ? permissionChecker.canSubmitPromotion(sourceSkill, userId, userNamespaceRoles)
                    : permissionChecker.canSubmitPromotion(sourceSkill, userId, userNamespaceRoles, platformRoles);
            if (!permitted) {
                throw new DomainForbiddenException("promotion.submit.no_permission");
            }
        }

        Namespace targetNamespace = namespaceRepository.findById(targetNamespaceId)
                .orElseThrow(() -> new DomainNotFoundException("namespace.not_found", targetNamespaceId));

        boolean boundMode = isBoundPromotionPair(sourceNamespace.getId(), targetNamespace.getId());
        SlarkAssetAuthorization.PromotionCheckResult slarkCheck = null;
        if (boundMode) {
            slarkCheck = requireSlarkPromotion(
                    SlarkAssetAuthorization.PromotionAction.SUBMIT,
                    sourceNamespace.getId(), targetNamespace.getId(), userId);
            assertBoundSourceVersionEligible(sourceVersion, slarkCheck.sourceScopeKind());
            requireSafeSecurityAudit(sourceVersion.getId());
        }

        mutationGuard.submission(sourceSkill, sourceVersion, targetNamespace);
        if (!sourceVersion.getSkillId().equals(sourceSkillId)) {
            throw new DomainBadRequestException("promotion.version_skill_mismatch", sourceVersionId, sourceSkillId);
        }
        assertSkillActive(sourceSkill);
        assertNamespaceActive(sourceNamespace);
        assertNamespaceActive(targetNamespace);

        if (boundMode) {
            slarkCheck = requireSlarkPromotion(
                    SlarkAssetAuthorization.PromotionAction.SUBMIT,
                    sourceNamespace.getId(), targetNamespace.getId(), userId);
            assertBoundSourceVersionEligible(sourceVersion, slarkCheck.sourceScopeKind());
            requireSafeSecurityAudit(sourceVersion.getId());
        } else {
            if (sourceVersion.getStatus() != SkillVersionStatus.PUBLISHED) {
                throw new DomainBadRequestException("promotion.version_not_published", sourceVersionId);
            }
            if (!(legacyAuth ? permissionChecker.canSubmitPromotion(sourceSkill, userId, userNamespaceRoles)
                    : permissionChecker.canSubmitPromotion(sourceSkill, userId, userNamespaceRoles, platformRoles))) {
                throw new DomainForbiddenException("promotion.submit.no_permission");
            }
            if (targetNamespace.getType() != NamespaceType.GLOBAL) {
                throw new DomainBadRequestException("promotion.target_not_global", targetNamespaceId);
            }
        }

        Optional<PromotionRequest> existingPending = boundMode
                ? promotionRequestRepository.findBySourceSkillIdAndTargetNamespaceIdAndStatus(
                        sourceSkillId, targetNamespaceId, ReviewTaskStatus.PENDING)
                : promotionRequestRepository.findBySourceSkillIdAndStatus(sourceSkillId, ReviewTaskStatus.PENDING);
        existingPending.ifPresent(existing -> {
            throw new DomainBadRequestException("promotion.duplicate_pending", sourceVersionId);
        });

        PromotionRequest request = new PromotionRequest(
                sourceSkillId, sourceVersionId, sourceNamespace.getId(), targetNamespaceId, userId);
        if (boundMode) {
            request.setSourceScopeKind(slarkCheck.sourceScopeKind());
            request.setTargetScopeKind(slarkCheck.targetScopeKind());
        }
        Optional<PromotionRequest> existingInitial = boundMode
                ? promotionRequestRepository.findActiveInitialBySourceSkillIdAndTargetNamespaceId(
                        sourceSkillId, targetNamespaceId)
                : promotionRequestRepository.findActiveInitialBySourceSkillId(sourceSkillId);
        existingInitial.ifPresent(initial -> {
            Skill target = requireActiveTarget(initial, sourceSkill, targetNamespaceId);
            assertTargetVersionAvailable(target.getId(), sourceVersion.getVersion());
            request.setRequestKind(PromotionRequestKind.UPDATE);
            request.setTargetSkillId(target.getId());
        });
        PromotionRequest saved = promotionRequestRepository.save(request);
        eventPublisher.publishEvent(new PromotionSubmittedEvent(
                saved.getId(), saved.getSourceSkillId(), saved.getSourceVersionId(),
                saved.getSubmittedBy()));
        return saved;
    }

    @Transactional
    public PromotionRequest submitPromotion(Long sourceSkillId, Long sourceVersionId,
                                            Long targetNamespaceId, String userId,
                                            Map<Long, NamespaceRole> userNamespaceRoles) {
        return submitPromotionInternal(sourceSkillId, sourceVersionId, targetNamespaceId, userId,
                userNamespaceRoles, Set.of(), true);
    }

    /**
     * Approves a promotion request and materializes a published copy of the
     * source version in the target global namespace.
     */
    @Transactional
    public PromotionRequest approvePromotion(Long promotionId, String reviewerId,
                                             String comment, Set<String> platformRoles,
                                             Set<String> submitterPlatformRoles) {
        PromotionRequest request = promotionRequestRepository.findById(promotionId)
                .orElseThrow(() -> new DomainNotFoundException("promotion.not_found", promotionId));

        mutationGuard.approval(request);
        if (request.getStatus() != ReviewTaskStatus.PENDING) {
            throw new DomainBadRequestException("promotion.not_pending", promotionId);
        }

        boolean boundMode = false;
        Long resolvedSourceNsId = null;
        if (slarkBindings != null) {
            resolvedSourceNsId = request.getSourceNamespaceId() != null
                    ? request.getSourceNamespaceId()
                    : skillRepository.findById(request.getSourceSkillId())
                            .map(Skill::getNamespaceId)
                            .orElseThrow(() -> new DomainNotFoundException("skill.not_found", request.getSourceSkillId()));
            boundMode = isBoundPromotionPair(resolvedSourceNsId, request.getTargetNamespaceId());
        }
        SlarkAssetAuthorization.PromotionCheckResult slarkCheck = null;
        if (boundMode) {
            slarkCheck = requireSlarkPromotion(
                    SlarkAssetAuthorization.PromotionAction.REVIEW,
                    resolvedSourceNsId, request.getTargetNamespaceId(), reviewerId);
        } else {
            if (!permissionChecker.canReviewPromotion(request, reviewerId, platformRoles)) {
                throw new DomainForbiddenException("promotion.no_permission");
            }
            Skill sourceSkill = skillRepository.findById(request.getSourceSkillId())
                    .orElseThrow(() -> new DomainNotFoundException("skill.not_found", request.getSourceSkillId()));
            Map<Long, NamespaceRole> submitterNamespaceRoles = namespaceMemberRepository
                    .findByNamespaceIdAndUserId(sourceSkill.getNamespaceId(), request.getSubmittedBy())
                    .map(NamespaceMember::getRole)
                    .map(role -> Map.of(sourceSkill.getNamespaceId(), role))
                    .orElseGet(Map::of);
            if (!permissionChecker.canSubmitPromotion(sourceSkill, request.getSubmittedBy(),
                    submitterNamespaceRoles, submitterPlatformRoles)) {
                throw new DomainForbiddenException("promotion.submit.no_permission");
            }
        }

        int updated = promotionRequestRepository.updateStatusWithVersion(
                promotionId, ReviewTaskStatus.APPROVED, reviewerId, comment,
                request.getTargetSkillId(), request.getVersion());
        if (updated == 0) {
            throw new ConcurrentModificationException("Promotion request was modified concurrently");
        }
        PromotionRequest approvedRequest = promotionRequestRepository.findById(promotionId)
                .orElseThrow(() -> new DomainNotFoundException("promotion.not_found", promotionId));

        Skill currentSourceSkill = skillRepository.findById(approvedRequest.getSourceSkillId())
                .orElseThrow(() -> new DomainNotFoundException("skill.not_found", approvedRequest.getSourceSkillId()));
        SkillVersion sourceVersion = skillVersionRepository.findById(approvedRequest.getSourceVersionId())
                .orElseThrow(() -> new DomainNotFoundException("skill_version.not_found", approvedRequest.getSourceVersionId()));

        SecurityAudit verifiedSourceScan = null;
        if (boundMode) {
            if (!sourceVersion.getSkillId().equals(currentSourceSkill.getId())) {
                throw new DomainBadRequestException("promotion.version_skill_mismatch",
                        sourceVersion.getId(), currentSourceSkill.getId());
            }
            assertBoundSourceVersionEligible(sourceVersion, slarkCheck.sourceScopeKind());
            verifiedSourceScan = requireSafeSecurityAudit(sourceVersion.getId());
        } else {
            if (!sourceVersion.getSkillId().equals(currentSourceSkill.getId())
                    || sourceVersion.getStatus() != SkillVersionStatus.PUBLISHED) {
                throw new DomainBadRequestException("promotion.version_not_published", sourceVersion.getId());
            }
        }
        assertSkillActive(currentSourceSkill);
        Namespace sourceNamespace = namespaceRepository.findById(currentSourceSkill.getNamespaceId())
                .orElseThrow(() -> new DomainNotFoundException("namespace.not_found", currentSourceSkill.getNamespaceId()));
        assertNamespaceActive(sourceNamespace);

        SkillVisibility targetVisibility = boundMode
                ? targetVisibilityForScope(slarkCheck.targetScopeKind())
                : SkillVisibility.PUBLIC;

        Skill targetSkill;
        if (approvedRequest.getRequestKind() == PromotionRequestKind.UPDATE) {
            Optional<PromotionRequest> initialOpt = boundMode
                    ? promotionRequestRepository.findActiveInitialBySourceSkillIdAndTargetNamespaceId(
                            currentSourceSkill.getId(), approvedRequest.getTargetNamespaceId())
                    : promotionRequestRepository.findActiveInitialBySourceSkillId(currentSourceSkill.getId());
            PromotionRequest initial = initialOpt
                    .orElseThrow(() -> new DomainBadRequestException("promotion.target_inactive", currentSourceSkill.getId()));
            targetSkill = requireActiveTarget(initial, currentSourceSkill, approvedRequest.getTargetNamespaceId());
            if (!targetSkill.getId().equals(approvedRequest.getTargetSkillId())) {
                throw new DomainBadRequestException("promotion.target_inactive", currentSourceSkill.getId());
            }
            assertTargetVersionAvailable(targetSkill.getId(), sourceVersion.getVersion());
            targetSkill.setDisplayName(currentSourceSkill.getDisplayName());
            targetSkill.setSummary(currentSourceSkill.getSummary());
        } else {
            Optional<PromotionRequest> activeInitial = boundMode
                    ? promotionRequestRepository.findActiveInitialBySourceSkillIdAndTargetNamespaceId(
                            currentSourceSkill.getId(), approvedRequest.getTargetNamespaceId())
                    : promotionRequestRepository.findActiveInitialBySourceSkillId(currentSourceSkill.getId());
            if (activeInitial.isPresent()) {
                throw new DomainBadRequestException("promotion.already_promoted", currentSourceSkill.getId());
            }
            assertTargetSkillNotExists(approvedRequest, currentSourceSkill);
            targetSkill = new Skill(approvedRequest.getTargetNamespaceId(), currentSourceSkill.getSlug(),
                    currentSourceSkill.getOwnerId(), targetVisibility);
            targetSkill.setDisplayName(currentSourceSkill.getDisplayName());
            targetSkill.setSummary(currentSourceSkill.getSummary());
            targetSkill.setSourceSkillId(currentSourceSkill.getId());
            targetSkill.setCreatedBy(reviewerId);
            targetSkill.setUpdatedBy(reviewerId);
            try {
                targetSkill = skillRepository.save(targetSkill);
            } catch (DataIntegrityViolationException ex) {
                throw duplicateTargetSkillConflict(currentSourceSkill.getSlug(), ex);
            }
        }

        // Create new immutable version snapshot copying metadata from source
        SkillVersion newVersion = new SkillVersion(targetSkill.getId(), sourceVersion.getVersion(),
                sourceVersion.getCreatedBy());
        newVersion.setStatus(SkillVersionStatus.PUBLISHED);
        newVersion.setPublishedAt(currentTime());
        newVersion.setRequestedVisibility(targetVisibility);
        newVersion.setChangelog(sourceVersion.getChangelog());
        newVersion.setParsedMetadataJson(sourceVersion.getParsedMetadataJson());
        newVersion.setManifestJson(sourceVersion.getManifestJson());
        newVersion.setFileCount(sourceVersion.getFileCount());
        newVersion.setTotalSize(sourceVersion.getTotalSize());
        newVersion.setBundleReady(sourceVersion.isBundleReady());
        newVersion.setDownloadReady(sourceVersion.isDownloadReady());
        newVersion.setPromotedFromSkillId(currentSourceSkill.getId());
        newVersion.setPromotedFromVersionId(sourceVersion.getId());
        newVersion.setPromotedFromScopeKind(boundMode ? slarkCheck.sourceScopeKind() : null);
        newVersion.setPromotedByRequestId(approvedRequest.getId());
        try {
            newVersion = skillVersionRepository.save(newVersion);
            skillVersionRepository.flush();
        } catch (DataIntegrityViolationException ex) {
            throw new DomainBadRequestException("promotion.target_version_conflict", sourceVersion.getVersion());
        }

        // Preserve verified SAFE scan snapshot on the immutable Copy-on-Promote version so
        // subsequent upward hops and SlarkDistributionService verify cleanly without re-uploading.
        if (verifiedSourceScan != null && securityAuditRepository != null) {
            SecurityAudit copiedScan = new SecurityAudit(
                    newVersion.getId(), verifiedSourceScan.getScannerType(), verifiedSourceScan.getTaskId());
            copiedScan.setScanId(verifiedSourceScan.getScanId());
            copiedScan.setVerdict(verifiedSourceScan.getVerdict());
            copiedScan.setIsSafe(verifiedSourceScan.getIsSafe());
            copiedScan.setMaxSeverity(verifiedSourceScan.getMaxSeverity());
            copiedScan.setFindingsCount(verifiedSourceScan.getFindingsCount());
            copiedScan.setFindings(verifiedSourceScan.getFindings());
            copiedScan.setScanDurationSeconds(verifiedSourceScan.getScanDurationSeconds());
            copiedScan.setScannedAt(verifiedSourceScan.getScannedAt());
            securityAuditRepository.save(copiedScan);
        }

        // Update skill's latest version
        targetSkill.setLatestVersionId(newVersion.getId());
        skillRepository.save(targetSkill);

        // Copy file records (reuse storageKey)
        List<SkillFile> sourceFiles = skillFileRepository.findByVersionId(approvedRequest.getSourceVersionId());
        Long newVersionId = newVersion.getId();
        List<SkillFile> copiedFiles = sourceFiles.stream()
                .map(f -> new SkillFile(newVersionId, f.getFilePath(), f.getFileSize(),
                        f.getContentType(), f.getSha256(), f.getStorageKey()))
                .toList();
        skillFileRepository.saveAll(copiedFiles);

        // Update promotion request with target skill id
        approvedRequest.setTargetSkillId(targetSkill.getId());
        approvedRequest.setTargetVersionId(newVersion.getId());
        PromotionRequest savedRequest = promotionRequestRepository.save(approvedRequest);

        eventPublisher.publishEvent(new SkillPublishedEvent(
                targetSkill.getId(), newVersion.getId(), reviewerId));
        eventPublisher.publishEvent(new PromotionApprovedEvent(
                approvedRequest.getId(), approvedRequest.getSourceSkillId(),
                reviewerId, approvedRequest.getSubmittedBy()));
        governanceNotificationService.notifyUser(
                approvedRequest.getSubmittedBy(),
                "PROMOTION",
                "PROMOTION_REQUEST",
                promotionId,
                "Promotion approved",
                AuditDetail.of("status", "APPROVED")
        );

        return savedRequest;
    }

    private void assertTargetSkillNotExists(PromotionRequest approvedRequest, Skill sourceSkill) {
        for (Skill existing : skillRepository.findByNamespaceIdAndSlug(
                approvedRequest.getTargetNamespaceId(), sourceSkill.getSlug())) {
            if (!skillVersionRepository.findBySkillIdAndStatus(
                            existing.getId(), SkillVersionStatus.PUBLISHED).isEmpty()) {
                throw duplicateTargetSkillConflict(sourceSkill.getSlug(), null);
            }
            if (existing.getOwnerId().equals(sourceSkill.getOwnerId())) {
                throw duplicateTargetSkillConflict(sourceSkill.getSlug(), null);
            }
        }
    }

    private Skill requireActiveTarget(PromotionRequest initial, Skill sourceSkill, Long targetNamespaceId) {
        Skill target = skillRepository.findById(initial.getTargetSkillId())
                .orElseThrow(() -> new DomainBadRequestException("promotion.target_inactive", sourceSkill.getId()));
        if (!target.getNamespaceId().equals(targetNamespaceId)
                || !sourceSkill.getId().equals(target.getSourceSkillId())
                || !sourceSkill.getOwnerId().equals(target.getOwnerId())
                || target.getStatus() != SkillStatus.ACTIVE || target.isHidden()) {
            throw new DomainBadRequestException("promotion.target_inactive", sourceSkill.getId());
        }
        return target;
    }

    private void assertTargetVersionAvailable(Long targetSkillId, String version) {
        if (skillVersionRepository.findBySkillIdAndVersion(targetSkillId, version).isPresent()) {
            throw new DomainBadRequestException("promotion.target_version_conflict", version);
        }
    }

    private void assertSkillActive(Skill skill) {
        if (skill.getStatus() != SkillStatus.ACTIVE || skill.isHidden()) {
            throw new DomainBadRequestException("promotion.source_inactive", skill.getId());
        }
    }

    private DomainBadRequestException duplicateTargetSkillConflict(String slug, Exception cause) {
        DomainBadRequestException ex = new DomainBadRequestException("promotion.target_skill_conflict", slug);
        if (cause != null) {
            ex.initCause(cause);
        }
        return ex;
    }

    /**
     * Rejects a pending promotion request without changing the source skill.
     */
    @Transactional
    public PromotionRequest rejectPromotion(Long promotionId, String reviewerId,
                                            String comment, Set<String> platformRoles) {
        PromotionRequest request = promotionRequestRepository.findById(promotionId)
                .orElseThrow(() -> new DomainNotFoundException("promotion.not_found", promotionId));

        mutationGuard.request(request);
        if (request.getStatus() != ReviewTaskStatus.PENDING) {
            throw new DomainBadRequestException("promotion.not_pending", promotionId);
        }

        boolean boundMode = false;
        Long resolvedSourceNsId = null;
        if (slarkBindings != null) {
            resolvedSourceNsId = request.getSourceNamespaceId() != null
                    ? request.getSourceNamespaceId()
                    : skillRepository.findById(request.getSourceSkillId())
                            .map(Skill::getNamespaceId)
                            .orElseThrow(() -> new DomainNotFoundException("skill.not_found", request.getSourceSkillId()));
            boundMode = isBoundPromotionPair(resolvedSourceNsId, request.getTargetNamespaceId());
        }
        if (boundMode) {
            requireSlarkPromotion(
                    SlarkAssetAuthorization.PromotionAction.REVIEW,
                    resolvedSourceNsId, request.getTargetNamespaceId(), reviewerId);
        } else if (!permissionChecker.canReviewPromotion(request, reviewerId, platformRoles)) {
            throw new DomainForbiddenException("promotion.no_permission");
        }

        int updated = promotionRequestRepository.updateStatusWithVersion(
                promotionId, ReviewTaskStatus.REJECTED, reviewerId, comment,
                request.getTargetSkillId(), request.getVersion());
        if (updated == 0) {
            throw new ConcurrentModificationException("Promotion request was modified concurrently");
        }
        syncPromotionRequestState(request, ReviewTaskStatus.REJECTED, reviewerId, comment);
        entityManager.detach(request);
        eventPublisher.publishEvent(new PromotionRejectedEvent(
                request.getId(), request.getSourceSkillId(),
                reviewerId, request.getSubmittedBy(), comment));
        governanceNotificationService.notifyUser(
                request.getSubmittedBy(),
                "PROMOTION",
                "PROMOTION_REQUEST",
                promotionId,
                "Promotion rejected",
                AuditDetail.of("status", "REJECTED")
        );

        return request;
    }

    public boolean canViewPromotion(PromotionRequest request, String userId, Set<String> platformRoles) {
        if (request.getSubmittedBy().equals(userId)) {
            return true;
        }
        Long sourceNsId = request.getSourceNamespaceId();
        if (sourceNsId == null) {
            sourceNsId = skillRepository.findById(request.getSourceSkillId())
                    .map(Skill::getNamespaceId).orElse(null);
        }
        if (sourceNsId != null && slarkBindings != null
                && (slarkBindings.isBound(sourceNsId) || slarkBindings.isBound(request.getTargetNamespaceId()))) {
            if (slarkAuthorization == null) return false;
            return slarkAuthorization.can(
                    SlarkAssetAuthorization.Operation.REVIEW,
                    request.getTargetNamespaceId(), null, userId).orElse(false);
        }
        return permissionChecker.canViewPromotion(request, userId, platformRoles);
    }

    @Transactional(readOnly = true)
    public PromotionState getSourceState(Long sourceSkillId, String userId,
                                         Map<Long, NamespaceRole> userNamespaceRoles,
                                         Set<String> platformRoles) {
        return getSourceState(sourceSkillId, null, userId, userNamespaceRoles, platformRoles);
    }

    @Transactional(readOnly = true)
    public PromotionState getSourceState(Long sourceSkillId, Long targetNamespaceId, String userId,
                                         Map<Long, NamespaceRole> userNamespaceRoles,
                                         Set<String> platformRoles) {
        Skill source = skillRepository.findById(sourceSkillId)
                .orElseThrow(() -> new DomainNotFoundException("skill.not_found", sourceSkillId));
        boolean boundSource = slarkBindings != null && slarkBindings.isBound(source.getNamespaceId());
        if (boundSource) {
            if (targetNamespaceId == null) {
                throw new DomainBadRequestException("promotion.target_namespace_required");
            }
            requireSlarkPromotion(SlarkAssetAuthorization.PromotionAction.SUBMIT,
                    source.getNamespaceId(), targetNamespaceId, userId);
        } else if (!permissionChecker.canSubmitPromotion(source, userId, userNamespaceRoles, platformRoles)) {
            throw new DomainForbiddenException("promotion.submit.no_permission");
        }
        PromotionRequest pending = targetNamespaceId != null
                ? promotionRequestRepository.findBySourceSkillIdAndTargetNamespaceIdAndStatus(
                        sourceSkillId, targetNamespaceId, ReviewTaskStatus.PENDING).orElse(null)
                : promotionRequestRepository.findBySourceSkillIdAndStatus(
                        sourceSkillId, ReviewTaskStatus.PENDING).orElse(null);
        PromotionRequest initial = targetNamespaceId != null
                ? promotionRequestRepository.findActiveInitialBySourceSkillIdAndTargetNamespaceId(
                        sourceSkillId, targetNamespaceId).orElse(null)
                : promotionRequestRepository.findActiveInitialBySourceSkillId(sourceSkillId).orElse(null);
        return buildPromotionState(source, pending, initial);
    }

    @Transactional(readOnly = true)
    public PromotionTargetState.SourceTargets getSourceTargets(Long sourceSkillId, String userId) {
        Skill source = skillRepository.findById(sourceSkillId)
                .orElseThrow(() -> new DomainNotFoundException("skill.not_found", sourceSkillId));
        if (slarkBindings == null || slarkAuthorization == null) {
            throw new DomainForbiddenException("promotion.submit.no_permission");
        }
        SlarkNamespaceBinding sourceBinding = slarkBindings.findByNamespaceId(source.getNamespaceId())
                .orElseThrow(() -> new DomainBadRequestException("promotion.native_targets_unsupported"));
        List<SlarkAssetAuthorization.PromotionTargetOption> options = slarkAuthorization
                .listPromotionTargets(source.getNamespaceId(), userId)
                .orElseThrow(() -> new DomainForbiddenException("promotion.submit.no_permission"));
        List<PromotionTargetState> states = options.stream().map(option -> {
            PromotionRequest pending = promotionRequestRepository
                    .findBySourceSkillIdAndTargetNamespaceIdAndStatus(
                            sourceSkillId, option.namespaceId(), ReviewTaskStatus.PENDING)
                    .orElse(null);
            PromotionRequest initial = promotionRequestRepository
                    .findActiveInitialBySourceSkillIdAndTargetNamespaceId(
                            sourceSkillId, option.namespaceId())
                    .orElse(null);
            PromotionState state = buildPromotionState(source, pending, initial);
            return new PromotionTargetState(
                    option.namespaceId(),
                    option.scopeKind(),
                    option.displayName(),
                    option.namespaceSlug(),
                    option.actorTargetRole(),
                    state.requestKind(),
                    state.targetSkillId(),
                    state.targetCurrentVersion(),
                    state.pendingPromotionId());
        }).toList();
        return new PromotionTargetState.SourceTargets(sourceSkillId, sourceBinding.scopeKind(), states);
    }

    private PromotionState buildPromotionState(Skill source, PromotionRequest pending, PromotionRequest initial) {
        if (initial == null) {
            return new PromotionState(pending != null ? "PENDING" : "INITIAL", null, null,
                    pending != null ? pending.getId() : null);
        }
        Skill target = skillRepository.findById(initial.getTargetSkillId())
                .orElseThrow(() -> new DomainBadRequestException("promotion.target_inactive", source.getId()));
        if (!source.getId().equals(target.getSourceSkillId())
                || !source.getOwnerId().equals(target.getOwnerId())
                || !initial.getTargetNamespaceId().equals(target.getNamespaceId())) {
            throw new DomainBadRequestException("promotion.target_inactive", source.getId());
        }
        String currentVersion = target.getLatestVersionId() == null ? null : skillVersionRepository
                .findById(target.getLatestVersionId()).map(SkillVersion::getVersion).orElse(null);
        return new PromotionState(pending != null ? "PENDING" : "UPDATE", target.getId(),
                currentVersion, pending != null ? pending.getId() : null);
    }

    private boolean isBoundPromotionPair(Long sourceNamespaceId, Long targetNamespaceId) {
        if (slarkBindings == null) return false;
        boolean sourceBound = slarkBindings.isBound(sourceNamespaceId);
        boolean targetBound = slarkBindings.isBound(targetNamespaceId);
        if (sourceBound != targetBound) {
            throw new DomainForbiddenException("error.forbidden");
        }
        return sourceBound;
    }

    private SlarkAssetAuthorization.PromotionCheckResult requireSlarkPromotion(
            SlarkAssetAuthorization.PromotionAction action,
            Long sourceNamespaceId,
            Long targetNamespaceId,
            String userId) {
        if (slarkAuthorization == null) {
            throw new DomainForbiddenException("error.forbidden");
        }
        var result = slarkAuthorization.checkPromotion(action, sourceNamespaceId, targetNamespaceId, userId)
                .orElseThrow(() -> new DomainForbiddenException("error.forbidden"));
        if (!result.eligible()) {
            throw new DomainForbiddenException(action == SlarkAssetAuthorization.PromotionAction.SUBMIT
                    ? "promotion.submit.no_permission" : "promotion.no_permission");
        }
        return result;
    }

    private void assertBoundSourceVersionEligible(SkillVersion version, String sourceScopeKind) {
        if ("personal".equals(sourceScopeKind)) {
            if (version.getStatus() != SkillVersionStatus.UPLOADED
                    && version.getStatus() != SkillVersionStatus.PUBLISHED) {
                throw new DomainBadRequestException("promotion.version_not_published", version.getId());
            }
            return;
        }
        if (version.getStatus() != SkillVersionStatus.PUBLISHED) {
            throw new DomainBadRequestException("promotion.version_not_published", version.getId());
        }
    }

    private SecurityAudit requireSafeSecurityAudit(Long versionId) {
        if (securityAuditRepository == null) {
            throw new DomainBadRequestException("promotion.scan_not_safe", versionId);
        }
        SecurityAudit scan = securityAuditRepository
                .findLatestActiveByVersionIdAndScannerType(versionId, ScannerType.SKILL_SCANNER)
                .orElseThrow(() -> new DomainBadRequestException("promotion.scan_not_safe", versionId));
        if (!versionId.equals(scan.getSkillVersionId())
                || scan.isDeleted()
                || scan.getScannedAt() == null
                || scan.getFailureReason() != null
                || scan.getVerdict() != SecurityVerdict.SAFE
                || !Boolean.TRUE.equals(scan.getIsSafe())) {
            throw new DomainBadRequestException("promotion.scan_not_safe", versionId);
        }
        return scan;
    }

    private static SkillVisibility targetVisibilityForScope(String targetScopeKind) {
        return "public".equals(targetScopeKind) ? SkillVisibility.PUBLIC : SkillVisibility.NAMESPACE_ONLY;
    }

    private void assertNamespaceActive(Namespace namespace) {
        if (namespace.getStatus() == NamespaceStatus.FROZEN) {
            throw new DomainBadRequestException("error.namespace.frozen", namespace.getSlug());
        }
        if (namespace.getStatus() == NamespaceStatus.ARCHIVED) {
            throw new DomainBadRequestException("error.namespace.archived", namespace.getSlug());
        }
    }

    private Instant currentTime() {
        return Instant.now(clock);
    }

    private void syncPromotionRequestState(PromotionRequest request,
                                           ReviewTaskStatus status,
                                           String reviewedBy,
                                           String comment) {
        request.setStatus(status);
        request.setReviewedBy(reviewedBy);
        request.setReviewComment(comment);
        request.setReviewedAt(currentTime());
    }
}
