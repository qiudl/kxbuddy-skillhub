package com.iflytek.skillhub.service;

import com.iflytek.skillhub.auth.rbac.RbacService;
import com.iflytek.skillhub.domain.audit.AuditDetail;
import com.iflytek.skillhub.domain.audit.AuditLogService;
import com.iflytek.skillhub.domain.namespace.NamespaceRole;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.review.PromotionRequest;
import com.iflytek.skillhub.domain.review.PromotionRequestRepository;
import com.iflytek.skillhub.domain.review.PromotionService;
import com.iflytek.skillhub.domain.review.PromotionState;
import com.iflytek.skillhub.domain.review.PromotionTargetState;
import com.iflytek.skillhub.domain.review.ReviewTaskStatus;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainForbiddenException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.SlarkAssetAuthorization;
import com.iflytek.skillhub.dto.PageResponse;
import com.iflytek.skillhub.dto.PromotionResponseDto;
import com.iflytek.skillhub.observability.RequestIdAccessor;
import com.iflytek.skillhub.repository.GovernanceQueryRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PromotionPortalAppService {

    private final PromotionService promotionService;
    private final PromotionRequestRepository promotionRequestRepository;
    private final GovernanceQueryRepository governanceQueryRepository;
    private final RbacService rbacService;
    private final AuditLogService auditLogService;
    private final RequestIdAccessor requestIdAccessor;
    private final SlarkNamespaceBindingRepository slarkBindings;
    private final SlarkAssetAuthorization slarkAuthorization;

    public PromotionPortalAppService(PromotionService promotionService,
                                     PromotionRequestRepository promotionRequestRepository,
                                     GovernanceQueryRepository governanceQueryRepository,
                                     RbacService rbacService,
                                     AuditLogService auditLogService,
                                     RequestIdAccessor requestIdAccessor) {
        this(promotionService, promotionRequestRepository, governanceQueryRepository,
                rbacService, auditLogService, requestIdAccessor, null, null);
    }

    @Autowired
    public PromotionPortalAppService(PromotionService promotionService,
                                     PromotionRequestRepository promotionRequestRepository,
                                     GovernanceQueryRepository governanceQueryRepository,
                                     RbacService rbacService,
                                     AuditLogService auditLogService,
                                     RequestIdAccessor requestIdAccessor,
                                     SlarkNamespaceBindingRepository slarkBindings,
                                     SlarkAssetAuthorization slarkAuthorization) {
        this.promotionService = promotionService;
        this.promotionRequestRepository = promotionRequestRepository;
        this.governanceQueryRepository = governanceQueryRepository;
        this.rbacService = rbacService;
        this.auditLogService = auditLogService;
        this.requestIdAccessor = requestIdAccessor;
        this.slarkBindings = slarkBindings;
        this.slarkAuthorization = slarkAuthorization;
    }

    @Transactional
    public PromotionResponseDto submitPromotion(Long sourceSkillId,
                                                Long sourceVersionId,
                                                Long targetNamespaceId,
                                                String userId,
                                                Map<Long, NamespaceRole> userNsRoles,
                                                AuditRequestContext auditContext) {
        PromotionRequest promotion = promotionService.submitPromotion(
                sourceSkillId,
                sourceVersionId,
                targetNamespaceId,
                userId,
                normalizeRoles(userNsRoles),
                platformRoles(userId)
        );
        recordAudit(
                "PROMOTION_SUBMIT",
                userId,
                promotion.getId(),
                auditContext,
                AuditDetail.builder()
                        .put("sourceSkillId", sourceSkillId)
                        .put("sourceVersionId", sourceVersionId)
                        .put("requestKind", promotion.getRequestKind().name())
                        .put("targetSkillId", promotion.getTargetSkillId())
                        .build()
        );
        return governanceQueryRepository.getPromotionResponse(promotion);
    }

    @Transactional
    public PromotionResponseDto approvePromotion(Long promotionId,
                                                 String comment,
                                                 String userId,
                                                 AuditRequestContext auditContext) {
        PromotionRequest pending = promotionRequestRepository.findById(promotionId)
                .orElseThrow(() -> new DomainNotFoundException("promotion.not_found", promotionId));
        PromotionRequest promotion = promotionService.approvePromotion(
                promotionId,
                userId,
                comment,
                platformRoles(userId),
                platformRoles(pending.getSubmittedBy())
        );
        recordAudit("PROMOTION_APPROVE", userId, promotion.getId(), auditContext,
                promotion.getRequestKind() == com.iflytek.skillhub.domain.review.PromotionRequestKind.INITIAL
                        ? detailWithComment(comment, promotion.getSubmittedBy().equals(userId))
                        : AuditDetail.builder()
                                .put("requestKind", promotion.getRequestKind().name())
                                .put("targetSkillId", promotion.getTargetSkillId())
                                .put("targetVersionId", promotion.getTargetVersionId())
                                .put("comment", comment)
                                .put("selfReview", promotion.getSubmittedBy().equals(userId) ? Boolean.TRUE : null)
                                .build());
        return governanceQueryRepository.getPromotionResponse(promotion);
    }

    @Transactional
    public PromotionResponseDto rejectPromotion(Long promotionId,
                                                String comment,
                                                String userId,
                                                AuditRequestContext auditContext) {
        PromotionRequest promotion = promotionService.rejectPromotion(
                promotionId,
                userId,
                comment,
                platformRoles(userId)
        );
        recordAudit("PROMOTION_REJECT", userId, promotion.getId(), auditContext,
                detailWithComment(comment, promotion.getSubmittedBy().equals(userId)));
        return governanceQueryRepository.getPromotionResponse(promotion);
    }

    public PageResponse<PromotionResponseDto> listPromotions(String status,
                                                             int page,
                                                             int size,
                                                             String sortBy,
                                                             String sortDirection,
                                                             String userId) {
        return listPromotions(status, null, false, page, size, sortBy, sortDirection, userId);
    }

    public PageResponse<PromotionResponseDto> listPromotions(String status,
                                                             Long targetNamespaceId,
                                                             boolean mine,
                                                             int page,
                                                             int size,
                                                             String sortBy,
                                                             String sortDirection,
                                                             String userId) {
        ReviewTaskStatus reviewStatus = parsePromotionStatus(status);
        Page<PromotionRequest> requests;
        if (mine) {
            requests = findMyPromotionRequests(userId, reviewStatus, page, size, sortBy, sortDirection);
        } else if (targetNamespaceId != null) {
            requireTargetPromotionReviewer(targetNamespaceId, userId);
            requests = findTargetPromotionRequests(targetNamespaceId, reviewStatus, page, size, sortBy, sortDirection);
        } else if (isPromotionAdmin(userId)) {
            requests = findPromotionRequests(reviewStatus, page, size, sortBy, sortDirection);
        } else {
            List<Long> authorizedTargets = resolveAuthorizedSlarkPromotionTargets(reviewStatus, userId);
            requests = authorizedTargets.isEmpty()
                    ? Page.empty(PageRequest.of(page, size))
                    : findTargetPromotionRequestsIn(authorizedTargets, reviewStatus, page, size, sortBy, sortDirection);
        }
        return PageResponse.from(new PageImpl<>(
                governanceQueryRepository.getPromotionResponses(requests.getContent()),
                requests.getPageable(),
                requests.getTotalElements()
        ));
    }

    public PageResponse<PromotionResponseDto> listPendingPromotions(int page, int size, String userId) {
        return listPendingPromotions(null, false, page, size, userId);
    }

    public PageResponse<PromotionResponseDto> listPendingPromotions(Long targetNamespaceId,
                                                                    boolean mine,
                                                                    int page,
                                                                    int size,
                                                                    String userId) {
        Pageable pageable = PageRequest.of(
                page,
                size,
                Sort.by(
                        new Sort.Order(Sort.Direction.DESC, "submittedAt"),
                        new Sort.Order(Sort.Direction.DESC, "id")
                )
        );
        Page<PromotionRequest> requests;
        if (mine) {
            requests = promotionRequestRepository.findBySubmittedByAndStatus(userId, ReviewTaskStatus.PENDING, pageable);
        } else if (targetNamespaceId != null) {
            requireTargetPromotionReviewer(targetNamespaceId, userId);
            requests = promotionRequestRepository.findByTargetNamespaceIdAndStatus(
                    targetNamespaceId, ReviewTaskStatus.PENDING, pageable);
        } else if (isPromotionAdmin(userId)) {
            requests = promotionRequestRepository.findByStatus(ReviewTaskStatus.PENDING, pageable);
        } else {
            List<Long> authorizedTargets = resolveAuthorizedSlarkPromotionTargets(ReviewTaskStatus.PENDING, userId);
            requests = authorizedTargets.isEmpty()
                    ? Page.empty(pageable)
                    : promotionRequestRepository.findByTargetNamespaceIdInAndStatus(
                            authorizedTargets, ReviewTaskStatus.PENDING, pageable);
        }
        return PageResponse.from(new PageImpl<>(
                governanceQueryRepository.getPromotionResponses(requests.getContent()),
                requests.getPageable(),
                requests.getTotalElements()
        ));
    }

    public PromotionResponseDto getPromotionDetail(Long promotionId, String userId) {
        PromotionRequest promotion = promotionRequestRepository.findById(promotionId)
                .orElseThrow(() -> new DomainNotFoundException("promotion.not_found", promotionId));
        if (!promotionService.canViewPromotion(promotion, userId, platformRoles(userId))) {
            throw new DomainForbiddenException("promotion.no_permission");
        }
        return governanceQueryRepository.getPromotionResponse(promotion);
    }

    public PromotionState getSourceState(Long sourceSkillId, String userId,
                                         Map<Long, NamespaceRole> userNsRoles) {
        return getSourceState(sourceSkillId, null, userId, userNsRoles);
    }

    public PromotionState getSourceState(Long sourceSkillId, Long targetNamespaceId, String userId,
                                         Map<Long, NamespaceRole> userNsRoles) {
        return promotionService.getSourceState(sourceSkillId, targetNamespaceId, userId, normalizeRoles(userNsRoles),
                platformRoles(userId));
    }

    public PromotionTargetState.SourceTargets getSourceTargets(Long sourceSkillId, String userId) {
        return promotionService.getSourceTargets(sourceSkillId, userId);
    }

    private ReviewTaskStatus parsePromotionStatus(String status) {
        if (status == null) {
            return ReviewTaskStatus.PENDING;
        }
        if (status.isBlank()) {
            throw new DomainBadRequestException("promotion.status.invalid", status);
        }
        try {
            ReviewTaskStatus parsed = ReviewTaskStatus.valueOf(status.toUpperCase(Locale.ROOT));
            return switch (parsed) {
                case PENDING, APPROVED, REJECTED -> parsed;
                default -> throw new DomainBadRequestException("promotion.status.invalid", status);
            };
        } catch (IllegalArgumentException ex) {
            throw new DomainBadRequestException("promotion.status.invalid", status);
        }
    }

    private Page<PromotionRequest> findPromotionRequests(ReviewTaskStatus status,
                                                         int page,
                                                         int size,
                                                         String sortBy,
                                                         String sortDirection) {
        if (status == ReviewTaskStatus.PENDING) {
            if (sortBy != null || sortDirection != null) {
                throw new DomainBadRequestException("promotion.sort.pending_unsupported");
            }
            return promotionRequestRepository.findByStatus(
                    status,
                    PageRequest.of(
                            page,
                            size,
                            Sort.by(
                                    new Sort.Order(Sort.Direction.DESC, "submittedAt"),
                                    new Sort.Order(Sort.Direction.DESC, "id")
                            )
                    )
            );
        }

        if (sortBy != null && (sortBy.isBlank() || !"reviewedAt".equals(sortBy))) {
            throw new DomainBadRequestException("promotion.sort.field.invalid", sortBy);
        }

        Sort.Direction direction = parsePromotionSortDirection(sortDirection);
        Pageable pageable = PageRequest.of(page, size);
        if (direction == Sort.Direction.ASC) {
            return promotionRequestRepository.findHistoryByStatusOrderByReviewedAtAsc(status, pageable);
        }
        return promotionRequestRepository.findHistoryByStatusOrderByReviewedAtDesc(status, pageable);
    }

    private Page<PromotionRequest> findTargetPromotionRequests(Long targetNamespaceId,
                                                               ReviewTaskStatus status,
                                                               int page,
                                                               int size,
                                                               String sortBy,
                                                               String sortDirection) {
        if (status == ReviewTaskStatus.PENDING) {
            if (sortBy != null || sortDirection != null) {
                throw new DomainBadRequestException("promotion.sort.pending_unsupported");
            }
            return promotionRequestRepository.findByTargetNamespaceIdAndStatus(
                    targetNamespaceId,
                    status,
                    PageRequest.of(
                            page,
                            size,
                            Sort.by(
                                    new Sort.Order(Sort.Direction.DESC, "submittedAt"),
                                    new Sort.Order(Sort.Direction.DESC, "id")
                            )
                    )
            );
        }
        if (sortBy != null && (sortBy.isBlank() || !"reviewedAt".equals(sortBy))) {
            throw new DomainBadRequestException("promotion.sort.field.invalid", sortBy);
        }
        Sort.Direction direction = parsePromotionSortDirection(sortDirection);
        Pageable pageable = PageRequest.of(page, size);
        if (direction == Sort.Direction.ASC) {
            return promotionRequestRepository.findHistoryByTargetNamespaceIdAndStatusOrderByReviewedAtAsc(
                    targetNamespaceId, status, pageable);
        }
        return promotionRequestRepository.findHistoryByTargetNamespaceIdAndStatusOrderByReviewedAtDesc(
                targetNamespaceId, status, pageable);
    }

    private Page<PromotionRequest> findMyPromotionRequests(String userId,
                                                           ReviewTaskStatus status,
                                                           int page,
                                                           int size,
                                                           String sortBy,
                                                           String sortDirection) {
        if (status == ReviewTaskStatus.PENDING) {
            if (sortBy != null || sortDirection != null) {
                throw new DomainBadRequestException("promotion.sort.pending_unsupported");
            }
            return promotionRequestRepository.findBySubmittedByAndStatus(
                    userId,
                    status,
                    PageRequest.of(
                            page,
                            size,
                            Sort.by(
                                    new Sort.Order(Sort.Direction.DESC, "submittedAt"),
                                    new Sort.Order(Sort.Direction.DESC, "id")
                            )
                    )
            );
        }
        if (sortBy != null && (sortBy.isBlank() || !"reviewedAt".equals(sortBy))) {
            throw new DomainBadRequestException("promotion.sort.field.invalid", sortBy);
        }
        Sort.Direction direction = parsePromotionSortDirection(sortDirection);
        Pageable pageable = PageRequest.of(page, size);
        if (direction == Sort.Direction.ASC) {
            return promotionRequestRepository.findHistoryBySubmittedByAndStatusOrderByReviewedAtAsc(
                    userId, status, pageable);
        }
        return promotionRequestRepository.findHistoryBySubmittedByAndStatusOrderByReviewedAtDesc(
                userId, status, pageable);
    }

    private void requireTargetPromotionReviewer(Long targetNamespaceId, String userId) {
        if (slarkBindings != null && slarkBindings.isBound(targetNamespaceId)) {
            if (slarkAuthorization == null
                    || !slarkAuthorization.can(
                            SlarkAssetAuthorization.Operation.REVIEW, targetNamespaceId, null, userId)
                    .orElse(false)) {
                throw new DomainForbiddenException("promotion.no_permission");
            }
            return;
        }
        requirePromotionAdmin(userId);
    }

    private Sort.Direction parsePromotionSortDirection(String sortDirection) {
        if (sortDirection == null) {
            return Sort.Direction.DESC;
        }
        if (sortDirection.isBlank()) {
            throw new DomainBadRequestException("promotion.sort.direction.invalid", sortDirection);
        }
        try {
            return Sort.Direction.valueOf(sortDirection.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new DomainBadRequestException("promotion.sort.direction.invalid", sortDirection);
        }
    }

    private Page<PromotionRequest> findTargetPromotionRequestsIn(List<Long> targetNamespaceIds,
                                                                 ReviewTaskStatus status,
                                                                 int page,
                                                                 int size,
                                                                 String sortBy,
                                                                 String sortDirection) {
        if (status == ReviewTaskStatus.PENDING) {
            if (sortBy != null || sortDirection != null) {
                throw new DomainBadRequestException("promotion.sort.pending_unsupported");
            }
            return promotionRequestRepository.findByTargetNamespaceIdInAndStatus(
                    targetNamespaceIds,
                    status,
                    PageRequest.of(
                            page,
                            size,
                            Sort.by(
                                    new Sort.Order(Sort.Direction.DESC, "submittedAt"),
                                    new Sort.Order(Sort.Direction.DESC, "id")
                            )
                    )
            );
        }
        if (sortBy != null && (sortBy.isBlank() || !"reviewedAt".equals(sortBy))) {
            throw new DomainBadRequestException("promotion.sort.field.invalid", sortBy);
        }
        Sort.Direction direction = parsePromotionSortDirection(sortDirection);
        Pageable pageable = PageRequest.of(page, size);
        if (direction == Sort.Direction.ASC) {
            return promotionRequestRepository.findHistoryByTargetNamespaceIdInAndStatusOrderByReviewedAtAsc(
                    targetNamespaceIds, status, pageable);
        }
        return promotionRequestRepository.findHistoryByTargetNamespaceIdInAndStatusOrderByReviewedAtDesc(
                targetNamespaceIds, status, pageable);
    }

    private List<Long> resolveAuthorizedSlarkPromotionTargets(ReviewTaskStatus status, String userId) {
        if (slarkBindings == null || slarkAuthorization == null) {
            throw new DomainForbiddenException("promotion.no_permission");
        }
        List<SlarkNamespaceBinding> activeBindings = slarkBindings.findAllActive();
        if (activeBindings.isEmpty()) {
            throw new DomainForbiddenException("promotion.no_permission");
        }
        List<Long> reviewableBindings = new ArrayList<>();
        for (SlarkNamespaceBinding binding : activeBindings) {
            if ("personal".equals(binding.scopeKind())) {
                continue;
            }
            long nsId;
            try {
                nsId = Long.parseLong(binding.namespaceId());
            } catch (NumberFormatException ignored) {
                continue;
            }
            try {
                if (slarkAuthorization.can(SlarkAssetAuthorization.Operation.REVIEW, nsId, null, userId)
                        .filter(Boolean::booleanValue)
                        .isPresent()) {
                    reviewableBindings.add(nsId);
                }
            } catch (RuntimeException ignored) {
                // Skip unauthorized scopes
            }
        }
        if (reviewableBindings.isEmpty()) {
            throw new DomainForbiddenException("promotion.no_permission");
        }
        return reviewableBindings;
    }

    private boolean isPromotionAdmin(String userId) {
        Set<String> platformRoles = platformRoles(userId);
        return platformRoles.contains("SKILL_ADMIN") || platformRoles.contains("SUPER_ADMIN");
    }

    private void requirePromotionAdmin(String userId) {
        if (!isPromotionAdmin(userId)) {
            throw new DomainForbiddenException("promotion.no_permission");
        }
    }

    private Set<String> platformRoles(String userId) {
        return rbacService.getUserRoleCodes(userId);
    }

    private Map<Long, NamespaceRole> normalizeRoles(Map<Long, NamespaceRole> userNsRoles) {
        return userNsRoles != null ? userNsRoles : Map.of();
    }

    private void recordAudit(String action,
                             String userId,
                             Long targetId,
                             AuditRequestContext auditContext,
                             String detailJson) {
        auditLogService.record(
                userId,
                action,
                "PROMOTION_REQUEST",
                targetId,
                requestIdAccessor.current(),
                auditContext != null ? auditContext.clientIp() : null,
                auditContext != null ? auditContext.userAgent() : null,
                detailJson
        );
    }

    private String detailWithComment(String comment, boolean selfReview) {
        boolean hasComment = comment != null && !comment.isBlank();
        return AuditDetail.builder()
                .put("comment", hasComment ? comment : null)
                .put("selfReview", selfReview ? Boolean.TRUE : null)
                .build();
    }
}
