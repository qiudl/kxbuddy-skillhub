package com.iflytek.skillhub.controller;

import com.iflytek.skillhub.TestRedisConfig;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceKey;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceTransitionCommand;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceTransitionResult;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "skillhub.auth.slark.enabled=true",
        "skillhub.auth.slark.origin=https://slark.example",
        "skillhub.auth.slark.public-origin=https://skills.example",
        "skillhub.auth.slark.client-id=slark",
        "skillhub.auth.slark.service-token=ssssssssssssssssssssssssssssssssssssssss",
        "skillhub.auth.slark.challenge-token=cccccccccccccccccccccccccccccccccccccccc",
        "skillhub.auth.slark.provisioning-enabled=true",
        "skillhub.auth.slark.controlled-activation-enabled=true",
        "skillhub.auth.slark.registry-id=registry",
        "skillhub.auth.slark.provision-token=pppppppppppppppppppppppppppppppppppppppp",
        "skillhub.auth.slark.release-commit=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "skillhub.auth.slark.image-digest=sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestRedisConfig.class)
class SlarkNamespaceTransitionSecurityTest {
    static final String PATH = "/api/v1/internal/slark/namespaces/transition";
    static final String TOKEN = "Bearer " + "p".repeat(40);
    static final String REQ_UUID = "12345678-1234-4234-8234-123456789abc";

    @Autowired MockMvc mvc;
    @MockBean SlarkNamespaceBindingRepository repository;

    @BeforeEach void setup() {
        when(repository.transition(any())).thenAnswer(call -> {
            SlarkNamespaceTransitionCommand cmd = call.getArgument(0);
            return new SlarkNamespaceTransitionResult(
                    cmd.key().registryId(),
                    cmd.key().scopeKind(),
                    cmd.key().ownerId(),
                    Long.toString(cmd.namespaceId()),
                    cmd.namespaceSlug(),
                    cmd.targetState(),
                    cmd.expectedRevision() + 1);
        });
    }

    private static String validPayload(String kind, String ownerId, long expectedRev, String targetState) {
        var key = new SlarkNamespaceKey("registry", kind, kind.equals("public") ? "public" : ownerId);
        String scope = kind.equals("public")
                ? "{\"kind\":\"public\"}"
                : "{\"kind\":\"" + kind + "\",\"ownerId\":\"" + ownerId + "\"}";
        return "{\"scope\":" + scope
                + ",\"namespaceId\":\"9007199254740993\""
                + ",\"namespaceSlug\":\"" + key.namespaceSlug() + "\""
                + ",\"expectedRevision\":" + expectedRev
                + ",\"targetState\":\"" + targetState + "\""
                + ",\"requestId\":\"" + REQ_UUID + "\""
                + ",\"reason\":\"REQ-20261227-0022 controlled activation\"}";
    }

    @Test void activatesAndFreezesAllFourScopesUsingServerProvenance() throws Exception {
        for (String kind : new String[]{"public", "organization", "project", "personal"}) {
            String owner = kind.equals("public") ? "public" : "owner-1";
            String body = validPayload(kind, owner, 0, "ACTIVE");
            mvc.perform(post(PATH).header("Authorization", TOKEN).contentType("application/json").content(body))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.registryId").value("registry"))
                    .andExpect(jsonPath("$.scopeKind").value(kind))
                    .andExpect(jsonPath("$.namespaceId").value("9007199254740993"))
                    .andExpect(jsonPath("$.provisionState").value("ACTIVE"))
                    .andExpect(jsonPath("$.revision").value(1));
        }
        var captor = org.mockito.ArgumentCaptor.forClass(SlarkNamespaceTransitionCommand.class);
        verify(repository, times(4)).transition(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(cmd -> {
            assertThat(cmd.releaseCommit()).isEqualTo("a".repeat(40));
            assertThat(cmd.imageDigest()).isEqualTo("sha256:" + "b".repeat(64));
            assertThat(cmd.requestId()).isEqualTo(UUID.fromString(REQ_UUID));
        });
    }

    @Test void rejectsMissingOrWrongCredentialsBeforeParsingBody() throws Exception {
        for (String token : new String[]{"", "Bearer user", "Bearer " + "s".repeat(40), "Bearer " + "c".repeat(40), TOKEN + "x"}) {
            mvc.perform(post(PATH).header("Authorization", token).contentType("application/json").content("{bad"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error").value("AUTH_REQUIRED"));
        }
        mvc.perform(post(PATH).header("Authorization", TOKEN).header("X-Mock-User-Id", "admin")
                        .contentType("application/json").content(validPayload("public", "public", 0, "ACTIVE")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("AUTH_REQUIRED"));
        verifyNoInteractions(repository);
    }

    @Test void rejectsClientProvenanceInjectionBadUuidSlugMismatchAndMalformedJson() throws Exception {
        var pubKey = new SlarkNamespaceKey("registry", "public", "public");
        String slug = pubKey.namespaceSlug();
        String[] invalidBodies = new String[]{
                "", "{}", "[]",
                // extra field attempting to inject releaseCommit
                "{\"scope\":{\"kind\":\"public\"},\"namespaceId\":\"10\",\"namespaceSlug\":\"" + slug + "\",\"expectedRevision\":0,\"targetState\":\"ACTIVE\",\"requestId\":\"" + REQ_UUID + "\",\"reason\":\"ok\",\"releaseCommit\":\"" + "f".repeat(40) + "\"}",
                // non-v4 UUID (v1)
                "{\"scope\":{\"kind\":\"public\"},\"namespaceId\":\"10\",\"namespaceSlug\":\"" + slug + "\",\"expectedRevision\":0,\"targetState\":\"ACTIVE\",\"requestId\":\"12345678-1234-1234-8234-123456789abc\",\"reason\":\"ok\"}",
                // negative revision
                "{\"scope\":{\"kind\":\"public\"},\"namespaceId\":\"10\",\"namespaceSlug\":\"" + slug + "\",\"expectedRevision\":-1,\"targetState\":\"ACTIVE\",\"requestId\":\"" + REQ_UUID + "\",\"reason\":\"ok\"}",
                // blank reason
                "{\"scope\":{\"kind\":\"public\"},\"namespaceId\":\"10\",\"namespaceSlug\":\"" + slug + "\",\"expectedRevision\":0,\"targetState\":\"ACTIVE\",\"requestId\":\"" + REQ_UUID + "\",\"reason\":\"   \"}",
                // invalid targetState
                "{\"scope\":{\"kind\":\"public\"},\"namespaceId\":\"10\",\"namespaceSlug\":\"" + slug + "\",\"expectedRevision\":0,\"targetState\":\"FROZEN\",\"requestId\":\"" + REQ_UUID + "\",\"reason\":\"ok\"}",
                // slug mismatch with scope
                "{\"scope\":{\"kind\":\"public\"},\"namespaceId\":\"10\",\"namespaceSlug\":\"forged-slug\",\"expectedRevision\":0,\"targetState\":\"ACTIVE\",\"requestId\":\"" + REQ_UUID + "\",\"reason\":\"ok\"}",
                // numeric namespaceId instead of string
                "{\"scope\":{\"kind\":\"public\"},\"namespaceId\":10,\"namespaceSlug\":\"" + slug + "\",\"expectedRevision\":0,\"targetState\":\"ACTIVE\",\"requestId\":\"" + REQ_UUID + "\",\"reason\":\"ok\"}",
                // trailing token
                validPayload("public", "public", 0, "ACTIVE") + " {}"
        };
        for (String body : invalidBodies) {
            mvc.perform(post(PATH).header("Authorization", TOKEN).contentType("application/json").content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
        }
        verifyNoInteractions(repository);
    }

    @Test void mapsNotFoundConflictAndUnavailableWithoutLeakingInternalDetails() throws Exception {
        String body = validPayload("project", "proj-1", 0, "ACTIVE");
        doThrow(new NoSuchElementException("secret binding id")).when(repository).transition(any());
        mvc.perform(post(PATH).header("Authorization", TOKEN).contentType("application/json").content(body))
                .andExpect(status().isNotFound())
                .andExpect(content().json("{\"error\":\"NAMESPACE_NOT_FOUND\"}"));

        doThrow(new DataIntegrityViolationException("secret SQL state 23514")).when(repository).transition(any());
        mvc.perform(post(PATH).header("Authorization", TOKEN).contentType("application/json").content(body))
                .andExpect(status().isConflict())
                .andExpect(content().json("{\"error\":\"TRANSITION_CONFLICT\"}"));

        doThrow(new IllegalStateException("secret db password")).when(repository).transition(any());
        mvc.perform(post(PATH).header("Authorization", TOKEN).contentType("application/json").content(body))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"error\":\"SLARK_UNAVAILABLE\"}"));
    }
}
