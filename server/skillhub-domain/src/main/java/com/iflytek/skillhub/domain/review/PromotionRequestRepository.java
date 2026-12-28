package com.iflytek.skillhub.domain.review;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Domain repository contract for promotion requests that copy or elevate one skill version into a
 * target catalog entry.
 */
public interface PromotionRequestRepository {
    PromotionRequest save(PromotionRequest request);
    Optional<PromotionRequest> findById(Long id);
    Optional<PromotionRequest> findBySourceVersionIdAndStatus(Long sourceVersionId, ReviewTaskStatus status);
    Optional<PromotionRequest> findBySourceSkillIdAndStatus(Long sourceSkillId, ReviewTaskStatus status);
    Optional<PromotionRequest> findBySourceSkillIdAndTargetNamespaceIdAndStatus(
            Long sourceSkillId, Long targetNamespaceId, ReviewTaskStatus status);
    Optional<PromotionRequest> findActiveInitialBySourceSkillId(Long sourceSkillId);
    Optional<PromotionRequest> findActiveInitialBySourceSkillIdAndTargetNamespaceId(
            Long sourceSkillId, Long targetNamespaceId);
    Page<PromotionRequest> findByStatus(ReviewTaskStatus status, Pageable pageable);
    Page<PromotionRequest> findByTargetNamespaceIdAndStatus(
            Long targetNamespaceId, ReviewTaskStatus status, Pageable pageable);
    default Page<PromotionRequest> findByTargetNamespaceIdInAndStatus(
            Collection<Long> targetNamespaceIds, ReviewTaskStatus status, Pageable pageable) {
        return Page.empty(pageable);
    }
    default List<Long> findDistinctTargetNamespaceIdsByStatus(ReviewTaskStatus status) {
        return List.of();
    }
    Page<PromotionRequest> findBySubmittedByAndStatus(
            String submittedBy, ReviewTaskStatus status, Pageable pageable);
    Page<PromotionRequest> findHistoryByStatusOrderByReviewedAtAsc(ReviewTaskStatus status, Pageable pageable);
    Page<PromotionRequest> findHistoryByStatusOrderByReviewedAtDesc(ReviewTaskStatus status, Pageable pageable);
    Page<PromotionRequest> findHistoryByTargetNamespaceIdAndStatusOrderByReviewedAtAsc(
            Long targetNamespaceId, ReviewTaskStatus status, Pageable pageable);
    Page<PromotionRequest> findHistoryByTargetNamespaceIdAndStatusOrderByReviewedAtDesc(
            Long targetNamespaceId, ReviewTaskStatus status, Pageable pageable);
    default Page<PromotionRequest> findHistoryByTargetNamespaceIdInAndStatusOrderByReviewedAtAsc(
            Collection<Long> targetNamespaceIds, ReviewTaskStatus status, Pageable pageable) {
        return Page.empty(pageable);
    }
    default Page<PromotionRequest> findHistoryByTargetNamespaceIdInAndStatusOrderByReviewedAtDesc(
            Collection<Long> targetNamespaceIds, ReviewTaskStatus status, Pageable pageable) {
        return Page.empty(pageable);
    }
    Page<PromotionRequest> findHistoryBySubmittedByAndStatusOrderByReviewedAtAsc(
            String submittedBy, ReviewTaskStatus status, Pageable pageable);
    Page<PromotionRequest> findHistoryBySubmittedByAndStatusOrderByReviewedAtDesc(
            String submittedBy, ReviewTaskStatus status, Pageable pageable);
    boolean existsByTargetNamespaceId(Long namespaceId);
    void deleteBySourceSkillIdOrTargetSkillId(Long sourceSkillId, Long targetSkillId);
    int updateStatusWithVersion(Long id, ReviewTaskStatus status, String reviewedBy,
                               String reviewComment, Long targetSkillId, Integer expectedVersion);
}
