package com.iflytek.skillhub.domain.namespace;

/** Result of an audited, CAS-guarded controlled namespace activation or deactivation transition. */
public record SlarkNamespaceTransitionResult(
        String registryId,
        String scopeKind,
        String ownerId,
        String namespaceId,
        String namespaceSlug,
        String provisionState,
        long revision
) {}
