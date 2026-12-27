package com.iflytek.skillhub.domain.review;

import java.util.List;

/** Per-target upward single-hop promotion option and live state for a source skill. */
public record PromotionTargetState(
        Long targetNamespaceId,
        String targetScopeKind,
        String targetDisplayName,
        String targetNamespaceSlug,
        String actorTargetRole,
        String state,
        Long targetSkillId,
        String currentTargetVersion,
        Long pendingPromotionId) {

    public record SourceTargets(
            Long sourceSkillId,
            String sourceScopeKind,
            List<PromotionTargetState> targets) {}
}
