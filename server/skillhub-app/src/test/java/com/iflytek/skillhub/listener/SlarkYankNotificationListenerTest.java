package com.iflytek.skillhub.listener;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.iflytek.skillhub.auth.slark.SlarkAgentBridgeClient;
import com.iflytek.skillhub.auth.slark.SlarkBridgeFailure;
import com.iflytek.skillhub.domain.event.SkillVersionYankedEvent;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** REQ-20261227-0023 PR-3: verifies Yank afterCommit propagation with retry and unbound-namespace skip. */
class SlarkYankNotificationListenerTest {

    @Test
    void skipsUnboundNamespaces() {
        var skills = mock(SkillRepository.class);
        var bindings = mock(SlarkNamespaceBindingRepository.class);
        var client = mock(SlarkAgentBridgeClient.class);

        Skill skill = mock(Skill.class);
        when(skill.getNamespaceId()).thenReturn(99L);
        when(skills.findById(10L)).thenReturn(Optional.of(skill));
        when(bindings.findByNamespaceId(99L)).thenReturn(Optional.empty());

        var listener = new SlarkYankNotificationListener(skills, bindings, client, new long[]{0L, 0L, 0L});
        listener.onSkillVersionYanked(new SkillVersionYankedEvent(10L, 20L, "usr-admin", true));

        verify(client, never()).notifyVersionYanked(anyString(), anyString(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void retriesTransientFailureAndSucceedsForBoundNamespace() {
        var skills = mock(SkillRepository.class);
        var bindings = mock(SlarkNamespaceBindingRepository.class);
        var client = mock(SlarkAgentBridgeClient.class);

        Skill skill = mock(Skill.class);
        when(skill.getNamespaceId()).thenReturn(5L);
        when(skills.findById(101L)).thenReturn(Optional.of(skill));
        when(bindings.findByNamespaceId(5L)).thenReturn(Optional.of(
                new SlarkNamespaceBinding("reg-1", "public", "public", "5", "slark-pub", "ACTIVE")));
        when(client.registryId()).thenReturn("reg-1");

        String expectedAssetId = SlarkAgentBridgeClient.deriveAssetId("reg-1", 101L);
        String expectedVersionId = SlarkAgentBridgeClient.deriveVersionId(expectedAssetId, 1001L);

        when(client.notifyVersionYanked(eq(expectedAssetId), eq(expectedVersionId), eq("VERSION_YANKED"), eq("usr-admin"), anyString(), anyLong()))
                .thenThrow(new SlarkBridgeFailure(503, "SLARK_UNAVAILABLE"))
                .thenReturn(JsonNodeFactory.instance.objectNode().put("ok", true));

        var listener = new SlarkYankNotificationListener(skills, bindings, client, new long[]{0L, 0L, 0L});
        listener.onSkillVersionYanked(new SkillVersionYankedEvent(101L, 1001L, "usr-admin", true));

        verify(client, times(2)).notifyVersionYanked(
                eq(expectedAssetId), eq(expectedVersionId), eq("VERSION_YANKED"), eq("usr-admin"), anyString(), anyLong());
    }
}
