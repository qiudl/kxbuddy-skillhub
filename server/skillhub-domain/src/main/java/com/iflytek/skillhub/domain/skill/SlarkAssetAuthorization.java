package com.iflytek.skillhub.domain.skill;

import java.util.List;
import java.util.Optional;

/** Live 4-tier role eligibility for bound assets, independent of frozen state, scans and version state.
 * Write operations (CREATE, SUBMIT, REVIEW) require the live tier maintainer role:
 * personal=owner only, project/organization=owner|admin only, public=platformAdmin only.
 * Empty means a native namespace; a failure must never be converted to native-role fallback. */
public interface SlarkAssetAuthorization {
    enum Operation { CREATE, SUBMIT, REVIEW, READ_REVIEW, READ }
    enum PromotionAction { SUBMIT, REVIEW, REVOKE }

    record PromotionCheckResult(
            String hop,
            String sourceScopeKind,
            String targetScopeKind,
            boolean eligible) {}

    record PromotionTargetOption(
            String scopeKind,
            String ownerId,
            Long namespaceId,
            String namespaceSlug,
            String displayName,
            String actorTargetRole) {}

    Optional<Boolean> can(Operation operation, Long namespaceId, Long skillId, String expectedLocalUserId);
    /** Enforce the immutable scope visibility mapping; native namespaces retain their own policy.
     * This is a content boundary, not a grant. Callers must also check live actor eligibility. */
    void assertVisibility(Long namespaceId, SkillVisibility visibility);
    /** Only the new-asset creation path may call this, inside its creation transaction. */
    void initializeCreator(Skill skill, String localUserId);

    /** Live single-hop promotion topology & role check for Slark-bound namespaces.
     * Empty means both namespaces are native (unbound); mixed bound/unbound throws denied. */
    default Optional<PromotionCheckResult> checkPromotion(
            PromotionAction action,
            Long sourceNamespaceId,
            Long targetNamespaceId,
            String expectedLocalUserId) {
        return Optional.empty();
    }

    /** Returns the bound Slark scope kind ("personal"|"project"|"organization"|"public") when bound, or empty if native. */
    default Optional<String> boundScopeKind(Long namespaceId) {
        return Optional.empty();
    }

    /** Live upward single-hop promotion target options for a Slark-bound source namespace.
     * Empty means the source namespace is native (unbound). */
    default Optional<List<PromotionTargetOption>> listPromotionTargets(
            Long sourceNamespaceId,
            String expectedLocalUserId) {
        return Optional.empty();
    }
}
