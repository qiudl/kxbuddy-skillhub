package com.iflytek.skillhub.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.iflytek.skillhub.TestRedisConfig;
import com.iflytek.skillhub.service.SlarkLegacyMigrationService;
import com.iflytek.skillhub.service.SlarkLegacyMigrationService.ImportResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "skillhub.auth.slark.enabled=true",
        "skillhub.auth.slark.origin=https://slark.example",
        "skillhub.auth.slark.public-origin=https://skills.example",
        "skillhub.auth.slark.client-id=slark",
        "skillhub.auth.slark.service-token=ssssssssssssssssssssssssssssssssssssssss",
        "skillhub.auth.slark.challenge-token=cccccccccccccccccccccccccccccccccccccccc",
        "skillhub.auth.slark.provisioning-enabled=true",
        "skillhub.auth.slark.registry-id=registry",
        "skillhub.auth.slark.provision-token=pppppppppppppppppppppppppppppppppppppppp"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestRedisConfig.class)
class SlarkLegacyMigrationSecurityTest {
    private static final String PATH = "/api/v1/internal/slark/migration/import-legacy-skill";
    private static final String TOKEN = "Bearer pppppppppppppppppppppppppppppppppppppppp";

    @Autowired
    MockMvc mvc;

    @MockBean
    SlarkLegacyMigrationService service;

    @Test
    void rejectsUnauthorizedTokensBeforeParsingBody() throws Exception {
        for (String token : new String[]{
                "",
                "Bearer wrong",
                "Bearer " + "s".repeat(40),
                "Bearer " + "c".repeat(40),
                TOKEN + "x"
        }) {
            mvc.perform(post(PATH).header("Authorization", token)
                            .contentType("application/json").content("{bad"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.error").value("AUTH_REQUIRED"));
        }
        mvc.perform(get(PATH).header("Authorization", TOKEN))
                .andExpect(status().is4xxClientError());
        verifyNoInteractions(service);
    }

    @Test
    void rejectsUnknownOrMissingFields() throws Exception {
        String missing = "{\"projectId\":\"p1\",\"legacySkillId\":\"s1\"}";
        mvc.perform(post(PATH).header("Authorization", TOKEN)
                        .contentType("application/json").content(missing))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));

        String extra = """
                {"projectId":"p1","legacySkillId":"s1","slug":"foo","displayName":"Foo",
                 "archiveBase64":"UEs=","archiveSha256":"%s","unexpected":true}
                """.formatted("a".repeat(64));
        mvc.perform(post(PATH).header("Authorization", TOKEN)
                        .contentType("application/json").content(extra))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
        verifyNoInteractions(service);
    }

    @Test
    void importsValidLegacyPayloadAndReturnsNoStoreHeader() throws Exception {
        String sha = "a".repeat(64);
        when(service.importLegacySkill(any())).thenReturn(new ImportResult(
                false, "registry", "42", "slark-p-1", "101", "202", "deploy-ops", "1.0.0", sha));

        String payload = """
                {"projectId":"p1","legacySkillId":"sk1","slug":"deploy-ops","displayName":"Deploy Ops",
                 "description":"Checklist","category":"ops","version":"1.0.0",
                 "archiveBase64":"UEs=","archiveSha256":"%s","actorUserId":"u1"}
                """.formatted(sha);

        mvc.perform(post(PATH).header("Authorization", TOKEN)
                        .contentType("application/json").content(payload))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.alreadyMigrated").value(false))
                .andExpect(jsonPath("$.skillId").value("101"))
                .andExpect(jsonPath("$.versionId").value("202"))
                .andExpect(jsonPath("$.slug").value("deploy-ops"));
        verify(service).importLegacySkill(any());
    }
}
