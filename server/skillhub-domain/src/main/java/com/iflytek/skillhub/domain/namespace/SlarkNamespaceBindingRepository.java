package com.iflytek.skillhub.domain.namespace;

/** Atomically reserves a new frozen namespace or returns the exact existing binding. */
public interface SlarkNamespaceBindingRepository {
    SlarkNamespaceBinding provision(SlarkNamespaceKey key, String clientId);

    /** Executes an audited, CAS-guarded PREPARED <-> ACTIVE transition via V70 slark_transition_namespace. */
    SlarkNamespaceTransitionResult transition(SlarkNamespaceTransitionCommand command);

    /** Bound namespaces use Slark authorization even after controlled activation. */
    boolean isBound(Long namespaceId);
    java.util.Optional<SlarkNamespaceBinding> findByNamespaceId(Long namespaceId);

    /** Lists all ACTIVE Slark-bound namespaces for live per-user namespace projection. */
    default java.util.List<SlarkNamespaceBinding> findAllActive() {
        return java.util.List.of();
    }
}
