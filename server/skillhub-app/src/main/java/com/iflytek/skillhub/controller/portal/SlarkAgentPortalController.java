package com.iflytek.skillhub.controller.portal;

import com.fasterxml.jackson.databind.JsonNode;
import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.auth.slark.SlarkAgentBridgeClient;
import com.iflytek.skillhub.auth.slark.SlarkBridgeClient;
import com.iflytek.skillhub.auth.slark.SlarkBridgeFailure;
import com.iflytek.skillhub.auth.slark.SlarkBridgeService;
import com.iflytek.skillhub.controller.BaseApiController;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.shared.exception.DomainNotFoundException;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.skill.SkillStatus;
import com.iflytek.skillhub.domain.skill.SkillVersionRepository;
import com.iflytek.skillhub.domain.skill.SkillVersionStatus;
import com.iflytek.skillhub.dto.ApiResponse;
import com.iflytek.skillhub.dto.ApiResponseFactory;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-20261227-0023 (SkillHub Phase 2 / PR-3, ai-proj #31602):
 * Portal proxy endpoints enabling SkillHub Web users signed in via Slark Bridge SSO
 * to list their live manageable KXBuddy Agents and trigger install/upgrade/rollback/remove.
 */
@RestController
@RequestMapping("/api/web/slark/agents")
@ConditionalOnExpression(
        "'${skillhub.auth.slark.enabled:false}' == 'true' && !'${skillhub.auth.slark.registry-id:}'.trim().isEmpty()")
public class SlarkAgentPortalController extends BaseApiController {
    private static final Set<String> VALID_ACTIONS = Set.of("install", "upgrade", "rollback", "remove");
    private static final Set<String> VALID_TARGET_KINDS = Set.of("personal", "team_project", "dsh_profile");

    private final SlarkAgentBridgeClient agentBridgeClient;
    private final SkillRepository skillRepository;
    private final SkillVersionRepository skillVersionRepository;
    private final SlarkNamespaceBindingRepository bindingRepository;

    public SlarkAgentPortalController(
            SlarkAgentBridgeClient agentBridgeClient,
            SkillRepository skillRepository,
            SkillVersionRepository skillVersionRepository,
            SlarkNamespaceBindingRepository bindingRepository,
            ApiResponseFactory responseFactory) {
        super(responseFactory);
        this.agentBridgeClient = agentBridgeClient;
        this.skillRepository = skillRepository;
        this.skillVersionRepository = skillVersionRepository;
        this.bindingRepository = bindingRepository;
    }

    public record TargetInput(
            String targetKind,
            String targetId,
            String projectId,
            String hostId,
            String expectedRevision) {}

    public record LifecycleProxyRequest(
            Long skillId,
            Long versionId,
            String action,
            List<TargetInput> targets,
            String idempotencyKey) {}

    @GetMapping("/manageable")
    public ApiResponse<JsonNode> listManageableAgents(
            @RequestParam(required = false) Long skillId,
            @RequestParam(required = false) Long versionId,
            HttpServletRequest request) {
        var grant = requireLiveGrant(request);
        String assetId = null;
        String slarkVersionId = null;
        String scopeKind = null;
        String scopeOwnerId = null;
        if (skillId != null) {
            var skill = skillRepository.findById(skillId)
                    .orElseThrow(() -> new DomainNotFoundException("error.skill.notFound", skillId));
            var binding = bindingRepository.findByNamespaceId(skill.getNamespaceId()).orElse(null);
            if (binding != null) {
                scopeKind = binding.scopeKind();
                scopeOwnerId = binding.ownerId();
            }
            assetId = SlarkAgentBridgeClient.deriveAssetId(agentBridgeClient.registryId(), skill.getId());
            if (versionId != null) {
                var version = skillVersionRepository.findById(versionId)
                        .filter(v -> skill.getId().equals(v.getSkillId()))
                        .orElseThrow(() -> new DomainNotFoundException("error.version.notFound", versionId));
                slarkVersionId = SlarkAgentBridgeClient.deriveVersionId(assetId, version.getId());
            }
        }
        JsonNode payload = agentBridgeClient.listManageableAgents(
                grant, assetId, slarkVersionId, scopeKind, scopeOwnerId);
        return ok("response.success.ok", payload);
    }

    @PostMapping("/lifecycle")
    public ApiResponse<JsonNode> applyLifecycle(
            @RequestBody LifecycleProxyRequest body,
            HttpServletRequest request) {
        var grant = requireLiveGrant(request);
        if (body == null
                || body.skillId() == null
                || body.action() == null
                || !VALID_ACTIONS.contains(body.action())
                || body.targets() == null
                || body.targets().isEmpty()
                || body.targets().size() > 50
                || body.idempotencyKey() == null
                || body.idempotencyKey().isBlank()) {
            throw new DomainBadRequestException("error.request.invalid");
        }
        var skill = skillRepository.findById(body.skillId())
                .orElseThrow(() -> new DomainNotFoundException("error.skill.notFound", body.skillId()));
        if (!"remove".equals(body.action()) && skill.getStatus() == SkillStatus.ARCHIVED) {
            throw new DomainBadRequestException("error.skill.archived");
        }
        String assetId = SlarkAgentBridgeClient.deriveAssetId(agentBridgeClient.registryId(), skill.getId());
        String slarkVersionId = null;
        if (body.versionId() != null) {
            var version = skillVersionRepository.findById(body.versionId())
                    .filter(v -> skill.getId().equals(v.getSkillId()))
                    .orElseThrow(() -> new DomainNotFoundException("error.version.notFound", body.versionId()));
            if (!"remove".equals(body.action()) && version.getStatus() == SkillVersionStatus.YANKED) {
                throw new DomainBadRequestException("error.version.yanked");
            }
            slarkVersionId = SlarkAgentBridgeClient.deriveVersionId(assetId, version.getId());
        } else if ("install".equals(body.action()) || "upgrade".equals(body.action())) {
            throw new DomainBadRequestException("error.request.invalid");
        }

        List<Map<String, Object>> normalizedTargets = new ArrayList<>(body.targets().size());
        for (TargetInput target : body.targets()) {
            if (target == null
                    || target.targetKind() == null
                    || !VALID_TARGET_KINDS.contains(target.targetKind())
                    || target.targetId() == null
                    || target.targetId().isBlank()
                    || target.expectedRevision() == null
                    || !target.expectedRevision().matches("^(?:0|[1-9][0-9]{0,17})$")) {
                throw new DomainBadRequestException("error.request.invalid");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("targetKind", target.targetKind());
            row.put("targetId", target.targetId());
            if (target.projectId() != null && !target.projectId().isBlank()) {
                row.put("projectId", target.projectId());
            }
            if (target.hostId() != null && !target.hostId().isBlank()) {
                row.put("hostId", target.hostId());
            }
            row.put("expectedRevision", target.expectedRevision());
            normalizedTargets.add(row);
        }

        JsonNode payload = agentBridgeClient.applyAgentLifecycle(
                grant,
                body.action(),
                assetId,
                slarkVersionId,
                normalizedTargets,
                body.idempotencyKey().trim());
        return ok("response.success.ok", payload);
    }

    @ExceptionHandler(SlarkBridgeFailure.class)
    public ResponseEntity<Map<String, Object>> handleBridgeFailure(SlarkBridgeFailure failure) {
        return ResponseEntity.status(failure.status())
                .header("Cache-Control", "no-store")
                .body(Map.of(
                        "code", failure.status(),
                        "msg", failure.getMessage(),
                        "error", failure.getMessage()));
    }

    private SlarkBridgeClient.Grant requireLiveGrant(HttpServletRequest request) {
        var session = request.getSession(false);
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        Object principalValue = authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                ? authentication.getPrincipal()
                : session == null ? null : session.getAttribute("platformPrincipal");
        Object stored = session == null ? null : session.getAttribute(SlarkBridgeService.SESSION_BINDING);
        if (!(principalValue instanceof PlatformPrincipal principal)
                || !"slark".equals(principal.oauthProvider())
                || !(stored instanceof SlarkBridgeService.SessionBinding binding)
                || !principal.userId().equals(binding.localUserId())
                || binding.grant().expiresAt() <= System.currentTimeMillis()) {
            throw new SlarkBridgeFailure(401, "SLARK_SESSION_INVALID");
        }
        return binding.grant();
    }
}
