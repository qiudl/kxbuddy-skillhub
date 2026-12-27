package com.iflytek.skillhub.domain.namespace;

import java.util.UUID;

/** Validated command for executing V70 {@code public.slark_transition_namespace}. */
public record SlarkNamespaceTransitionCommand(
        SlarkNamespaceKey key,
        long namespaceId,
        String namespaceSlug,
        long expectedRevision,
        String targetState,
        UUID requestId,
        String releaseCommit,
        String imageDigest,
        String reason
) {
    public SlarkNamespaceTransitionCommand {
        if (key == null
                || namespaceId <= 0
                || namespaceSlug == null
                || !namespaceSlug.equals(key.namespaceSlug())
                || expectedRevision < 0
                || (!"ACTIVE".equals(targetState) && !"PREPARED".equals(targetState))
                || requestId == null
                || requestId.version() != 4
                || releaseCommit == null
                || !releaseCommit.matches("[0-9a-f]{40}")
                || imageDigest == null
                || !imageDigest.matches("sha256:[0-9a-f]{64}")
                || reason == null
                || reason.trim().isEmpty()
                || reason.trim().length() > 2000) {
            throw new IllegalArgumentException("Invalid Slark namespace transition command");
        }
    }
}
