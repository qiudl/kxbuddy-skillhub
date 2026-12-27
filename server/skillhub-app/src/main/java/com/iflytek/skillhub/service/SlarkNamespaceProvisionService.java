package com.iflytek.skillhub.service;

import com.iflytek.skillhub.auth.slark.SlarkNamespaceProvisionSettings;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceKey;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceTransitionCommand;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceTransitionResult;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Coordinates trusted provision and controlled activation requests; never accepts registry/release provenance from clients. */
@Service
@ConditionalOnProperty(prefix = "skillhub.auth.slark", name = {"enabled", "provisioning-enabled"}, havingValue = "true")
public class SlarkNamespaceProvisionService {
    private final SlarkNamespaceBindingRepository repository;
    private final SlarkNamespaceProvisionSettings settings;
    public SlarkNamespaceProvisionService(SlarkNamespaceBindingRepository repository, SlarkNamespaceProvisionSettings settings) {
        this.repository = repository; this.settings = settings;
    }
    public SlarkNamespaceBinding provision(String kind, String ownerId) {
        return repository.provision(new SlarkNamespaceKey(settings.registryId(), kind, ownerId), settings.clientId());
    }
    public SlarkNamespaceTransitionResult transition(
            String kind,
            String ownerId,
            long namespaceId,
            String namespaceSlug,
            long expectedRevision,
            String targetState,
            UUID requestId,
            String reason) {
        if (!settings.controlledActivationEnabled()) {
            throw new IllegalStateException("Slark controlled namespace activation is disabled");
        }
        var key = new SlarkNamespaceKey(settings.registryId(), kind, ownerId);
        var command = new SlarkNamespaceTransitionCommand(
                key,
                namespaceId,
                namespaceSlug,
                expectedRevision,
                targetState,
                requestId,
                settings.releaseCommit(),
                settings.imageDigest(),
                reason);
        return repository.transition(command);
    }
}
