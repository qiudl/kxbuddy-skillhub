package com.iflytek.skillhub.controller;

import com.iflytek.skillhub.TestRedisConfig;
import com.iflytek.skillhub.controller.portal.SlarkAgentPortalController;
import com.iflytek.skillhub.listener.SlarkYankNotificationListener;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Regression test for REQ-20261227-0023: ensures SlarkAgentPortalController and
 * SlarkYankNotificationListener are deterministically registered via property
 * conditions (not @ConditionalOnBean on @ComponentScan classes) whenever Slark
 * bridge + registry-id are enabled.
 */
@SpringBootTest(properties = {
        "skillhub.auth.slark.enabled=true",
        "skillhub.auth.slark.registry-id=reg-e2e-test",
        "skillhub.auth.slark.origin=https://slark.example",
        "skillhub.auth.slark.public-origin=https://skills.example",
        "skillhub.auth.slark.client-id=slark",
        "skillhub.auth.slark.service-token=ssssssssssssssssssssssssssssssssssssssss",
        "skillhub.auth.slark.challenge-token=cccccccccccccccccccccccccccccccccccccccc"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestRedisConfig.class)
class SlarkAgentPortalRegistrationTest {

    @Autowired ApplicationContext context;
    @Autowired MockMvc mvc;

    @Test
    void registersAgentPortalControllerAndYankListenerWhenSlarkRegistryEnabled() throws Exception {
        assertThat(context.getBeansOfType(SlarkAgentPortalController.class)).hasSize(1);
        assertThat(context.getBeansOfType(SlarkYankNotificationListener.class)).hasSize(1);

        // Endpoint must be mapped by SlarkAgentPortalController (returning 401/403, never 404/500 NoResourceFoundException)
        mvc.perform(get("/api/web/slark/agents/manageable"))
                .andExpect(status().isUnauthorized());
    }
}
