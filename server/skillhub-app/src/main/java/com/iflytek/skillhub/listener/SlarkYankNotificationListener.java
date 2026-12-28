package com.iflytek.skillhub.listener;

import com.iflytek.skillhub.auth.slark.SlarkAgentBridgeClient;
import com.iflytek.skillhub.domain.event.SkillVersionYankedEvent;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * REQ-20261227-0023 (SkillHub Phase 2 / PR-3, ai-proj #31602):
 * After a skill version Yank commits in SkillHub, asynchronously notify KXBuddy's
 * `/api/internal/skillhub/events/version-yanked` endpoint with bounded exponential
 * backoff (3 attempts) so equipped hosted & DSH agents are immediately invalidated.
 */
@Component
@ConditionalOnExpression(
        "'${skillhub.auth.slark.enabled:false}' == 'true' && !'${skillhub.auth.slark.registry-id:}'.trim().isEmpty()")
public class SlarkYankNotificationListener {
    private static final Logger log = LoggerFactory.getLogger(SlarkYankNotificationListener.class);
    private static final long[] DEFAULT_BACKOFF_MS = {0L, 500L, 1500L};

    private final SkillRepository skillRepository;
    private final SlarkNamespaceBindingRepository bindingRepository;
    private final SlarkAgentBridgeClient agentBridgeClient;
    private final long[] backoffMs;

    @Autowired
    public SlarkYankNotificationListener(
            SkillRepository skillRepository,
            SlarkNamespaceBindingRepository bindingRepository,
            SlarkAgentBridgeClient agentBridgeClient) {
        this(skillRepository, bindingRepository, agentBridgeClient, DEFAULT_BACKOFF_MS);
    }

    SlarkYankNotificationListener(
            SkillRepository skillRepository,
            SlarkNamespaceBindingRepository bindingRepository,
            SlarkAgentBridgeClient agentBridgeClient,
            long[] backoffMs) {
        this.skillRepository = skillRepository;
        this.bindingRepository = bindingRepository;
        this.agentBridgeClient = agentBridgeClient;
        this.backoffMs = backoffMs;
    }

    @Async("skillhubEventExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSkillVersionYanked(SkillVersionYankedEvent event) {
        if (event == null || event.skillId() == null || event.versionId() == null) {
            return;
        }
        var skillOpt = skillRepository.findById(event.skillId());
        if (skillOpt.isEmpty()) {
            return;
        }
        var skill = skillOpt.get();
        var bindingOpt = bindingRepository.findByNamespaceId(skill.getNamespaceId());
        if (bindingOpt.isEmpty()) {
            // Non-Slark-bound namespace; nothing to propagate to KXBuddy.
            return;
        }
        String registryId = agentBridgeClient.registryId();
        String assetId = SlarkAgentBridgeClient.deriveAssetId(registryId, event.skillId());
        String versionId = SlarkAgentBridgeClient.deriveVersionId(assetId, event.versionId());
        String eventId = "yank-" + event.skillId() + "-" + event.versionId() + "-" + UUID.randomUUID();
        long yankedAt = System.currentTimeMillis();

        Exception lastError = null;
        for (int attempt = 0; attempt < backoffMs.length; attempt++) {
            long delay = backoffMs[attempt];
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    log.warn("Interrupted while backing off Slark Yank notification skillId={} versionId={}",
                            event.skillId(), event.versionId());
                    return;
                }
            }
            try {
                agentBridgeClient.notifyVersionYanked(
                        assetId,
                        versionId,
                        "VERSION_YANKED",
                        event.actorUserId(),
                        eventId,
                        yankedAt);
                log.info("Propagated Slark Yank invalidation skillId={} versionId={} assetId={} attempt={}",
                        event.skillId(), event.versionId(), assetId, attempt + 1);
                return;
            } catch (Exception ex) {
                lastError = ex;
                log.warn("Slark Yank notification attempt {}/{} failed skillId={} versionId={}: {}",
                        attempt + 1, backoffMs.length, event.skillId(), event.versionId(), ex.getMessage());
            }
        }
        log.error("Exhausted {} retries notifying KXBuddy of Yanked version skillId={} versionId={}; pull reconcile will cover",
                backoffMs.length, event.skillId(), event.versionId(), lastError);
    }
}
