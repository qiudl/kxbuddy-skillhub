package com.iflytek.skillhub.auth.slark;

import com.iflytek.skillhub.auth.rbac.PlatformPrincipal;
import com.iflytek.skillhub.auth.repository.IdentityBindingRepository;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBinding;
import com.iflytek.skillhub.domain.namespace.SlarkNamespaceBindingRepository;
import com.iflytek.skillhub.domain.shared.exception.DomainBadRequestException;
import com.iflytek.skillhub.domain.skill.SlarkAssetAuthorization;
import com.iflytek.skillhub.domain.skill.SlarkAssetMaintainerRepository;
import com.iflytek.skillhub.domain.skill.Skill;
import com.iflytek.skillhub.domain.skill.SkillVisibility;
import com.iflytek.skillhub.domain.skill.SkillRepository;
import com.iflytek.skillhub.domain.user.UserAccountRepository;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** REQ-20261013-0021 M1-10. Native roles never supply Slark scope or maintainer rights.
 * Namespace writability and pinned version/scanner checks remain mandatory in operation services. */
@Service
public class SlarkAssetAuthorizationService implements SlarkAssetAuthorization {
    private final SlarkNamespaceBindingRepository bindings;
    private final SlarkAssetMaintainerRepository maintainers;
    private final SkillRepository skills;
    private final UserAccountRepository users;
    private final IdentityBindingRepository identities;
    private final ObjectProvider<SlarkScopeAuthorityClient> clients;

    public SlarkAssetAuthorizationService(SlarkNamespaceBindingRepository bindings,
            SlarkAssetMaintainerRepository maintainers, SkillRepository skills, UserAccountRepository users,
            IdentityBindingRepository identities, ObjectProvider<SlarkScopeAuthorityClient> clients) {
        this.bindings = bindings; this.maintainers = maintainers; this.skills = skills;
        this.users = users; this.identities = identities; this.clients = clients;
    }

    @Override public Optional<String> boundScopeKind(Long namespaceId) {
        if (namespaceId == null) return Optional.empty();
        try {
            return bindings.findByNamespaceId(namespaceId).map(SlarkNamespaceBinding::scopeKind);
        } catch (Exception unavailable) {
            throw SlarkAssetAuthorizationFailure.unavailable();
        }
    }

    @Override public Optional<Boolean> can(Operation operation, Long namespaceId, Long skillId, String expectedLocalUserId) {
        try {
            var binding = bindings.findByNamespaceId(namespaceId);
            if (binding.isEmpty()) return Optional.empty();
            if (operation == null) return Optional.of(false);
            // Eligibility must not expose staged content before activation.
            if ((operation == Operation.READ_REVIEW || operation == Operation.READ)
                    && !"ACTIVE".equals(binding.get().provisionState())) {
                return Optional.of(false);
            }
            if (operation == Operation.SUBMIT && (skillId == null || expectedLocalUserId == null)) return Optional.of(false);
            if (skillId != null && skills.findById(skillId).filter(s -> namespaceId.equals(s.getNamespaceId())).isEmpty())
                return Optional.of(false);
            if (operation == Operation.READ && expectedLocalUserId == null) {
                return Optional.of("public".equals(binding.get().scopeKind()));
            }
            var actor = resolve(binding.get(), expectedLocalUserId);
            var facts = actor.facts();
            if (facts.scope().scopeKind().equals("personal"))
                return Optional.of(facts.subject().equals(facts.scope().ownerId()));
            boolean tierAdmin = isTierMaintainer(facts);
            return Optional.of(switch (operation) {
                case CREATE, SUBMIT, REVIEW -> tierAdmin;
                case READ_REVIEW -> tierAdmin || (skillId != null && maintainers.isActive(namespaceId, skillId, facts.subject(), actor.localUserId()));
                case READ -> "public".equals(facts.scope().scopeKind())
                        || "owner".equals(facts.membershipRole())
                        || "admin".equals(facts.membershipRole())
                        || "member".equals(facts.membershipRole());
            });
        } catch (SlarkAssetAuthorizationFailure failure) { throw failure; }
        catch (Exception unavailable) { throw SlarkAssetAuthorizationFailure.unavailable(); }
    }

    @Override public void assertVisibility(Long namespaceId, SkillVisibility visibility) {
        try {
            var binding = bindings.findByNamespaceId(namespaceId);
            if (binding.isEmpty()) return;
            SkillVisibility required = switch (binding.get().scopeKind()) {
                case "public" -> SkillVisibility.PUBLIC;
                case "organization", "project" -> SkillVisibility.NAMESPACE_ONLY;
                case "personal" -> SkillVisibility.PRIVATE;
                default -> throw SlarkAssetAuthorizationFailure.unavailable();
            };
            if (visibility != required) throw SlarkAssetAuthorizationFailure.denied();
        } catch (SlarkAssetAuthorizationFailure failure) { throw failure; }
        catch (Exception unavailable) { throw SlarkAssetAuthorizationFailure.unavailable(); }
    }

    @Override public void initializeCreator(Skill skill, String localUserId) {
        try {
            var binding = bindings.findByNamespaceId(skill.getNamespaceId());
            if (binding.isEmpty()) return;
            if (!localUserId.equals(skill.getOwnerId())) throw SlarkAssetAuthorizationFailure.denied();
            var actor = resolve(binding.get(), localUserId);
            if (!isTierMaintainer(actor.facts())) throw SlarkAssetAuthorizationFailure.denied();
            maintainers.initializeCreator(skill.getNamespaceId(), skill.getId(), actor.facts().subject(), actor.localUserId());
        } catch (SlarkAssetAuthorizationFailure failure) { throw failure; }
        catch (Exception unavailable) { throw SlarkAssetAuthorizationFailure.unavailable(); }
    }

    private static boolean isTierMaintainer(SlarkScopeAuthorityClient.Facts facts) {
        return switch (facts.scope().scopeKind()) {
            case "personal" -> facts.subject().equals(facts.scope().ownerId());
            case "public" -> facts.platformAdmin();
            case "organization", "project" ->
                    "owner".equals(facts.membershipRole()) || "admin".equals(facts.membershipRole());
            default -> false;
        };
    }

    @Override public Optional<PromotionCheckResult> checkPromotion(
            PromotionAction action,
            Long sourceNamespaceId,
            Long targetNamespaceId,
            String expectedLocalUserId) {
        try {
            var sourceBinding = sourceNamespaceId == null ? Optional.<SlarkNamespaceBinding>empty()
                    : bindings.findByNamespaceId(sourceNamespaceId);
            var targetBinding = targetNamespaceId == null ? Optional.<SlarkNamespaceBinding>empty()
                    : bindings.findByNamespaceId(targetNamespaceId);
            if (sourceBinding.isEmpty() && targetBinding.isEmpty()) return Optional.empty();
            if (sourceBinding.isEmpty() || targetBinding.isEmpty() || action == null) {
                throw SlarkAssetAuthorizationFailure.denied();
            }
            var session = resolveSession(expectedLocalUserId);
            var client = clients.getIfAvailable();
            if (client == null) throw SlarkAssetAuthorizationFailure.unavailable();
            try {
                var facts = client.checkPromotion(
                        session.grant(),
                        action.name().toLowerCase(Locale.ROOT),
                        sourceBinding.get(),
                        targetBinding.get());
                if (session.grant().expiresAt() <= System.currentTimeMillis()) {
                    throw SlarkAssetAuthorizationFailure.invalid();
                }
                return Optional.of(new PromotionCheckResult(
                        facts.hop(), facts.sourceScopeKind(), facts.targetScopeKind(), facts.eligible()));
            } catch (SlarkBridgeFailure failure) {
                if (failure.status() == 400) throw new DomainBadRequestException("promotion.invalid_hop");
                if (failure.status() == 401) throw SlarkAssetAuthorizationFailure.invalid();
                if (failure.status() == 403) throw SlarkAssetAuthorizationFailure.denied();
                throw SlarkAssetAuthorizationFailure.unavailable();
            }
        } catch (SlarkAssetAuthorizationFailure | DomainBadRequestException failure) { throw failure; }
        catch (Exception unavailable) { throw SlarkAssetAuthorizationFailure.unavailable(); }
    }

    @Override public Optional<List<PromotionTargetOption>> listPromotionTargets(
            Long sourceNamespaceId,
            String expectedLocalUserId) {
        try {
            var sourceBinding = sourceNamespaceId == null ? Optional.<SlarkNamespaceBinding>empty()
                    : bindings.findByNamespaceId(sourceNamespaceId);
            if (sourceBinding.isEmpty()) return Optional.empty();
            var session = resolveSession(expectedLocalUserId);
            var client = clients.getIfAvailable();
            if (client == null) throw SlarkAssetAuthorizationFailure.unavailable();
            try {
                var targets = client.listPromotionTargets(session.grant(), sourceBinding.get());
                if (session.grant().expiresAt() <= System.currentTimeMillis()) {
                    throw SlarkAssetAuthorizationFailure.invalid();
                }
                return Optional.of(targets.stream()
                        .map(t -> new PromotionTargetOption(
                                t.scopeKind(), t.ownerId(), t.namespaceId(),
                                t.namespaceSlug(), t.displayName(), t.actorTargetRole()))
                        .toList());
            } catch (SlarkBridgeFailure failure) {
                if (failure.status() == 400) throw new DomainBadRequestException("promotion.invalid_hop");
                if (failure.status() == 401) throw SlarkAssetAuthorizationFailure.invalid();
                if (failure.status() == 403) throw SlarkAssetAuthorizationFailure.denied();
                throw SlarkAssetAuthorizationFailure.unavailable();
            }
        } catch (SlarkAssetAuthorizationFailure | DomainBadRequestException failure) { throw failure; }
        catch (Exception unavailable) { throw SlarkAssetAuthorizationFailure.unavailable(); }
    }

    private record Actor(String localUserId, SlarkScopeAuthorityClient.Facts facts) {}
    private record BridgeSession(String localUserId, SlarkBridgeClient.Grant grant) {}

    private BridgeSession resolveSession(String expectedLocalUserId) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes))
            throw SlarkAssetAuthorizationFailure.invalid();
        var request = attributes.getRequest();
        if (request.getHeader("Authorization") != null || request.getHeader("X-Mock-User-Id") != null)
            throw SlarkAssetAuthorizationFailure.invalid();
        var session = request.getSession(false);
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        Object principalValue = authentication != null && authentication.isAuthenticated() && !(authentication instanceof AnonymousAuthenticationToken)
                ? authentication.getPrincipal() : session == null ? null : session.getAttribute("platformPrincipal");
        Object stored = session == null ? null : session.getAttribute(SlarkBridgeService.SESSION_BINDING);
        if (!(principalValue instanceof PlatformPrincipal principal) || !"slark".equals(principal.oauthProvider())
                || !(stored instanceof SlarkBridgeService.SessionBinding bridge)
                || !principal.userId().equals(bridge.localUserId())
                || (expectedLocalUserId != null && !expectedLocalUserId.equals(principal.userId()))
                || bridge.grant().expiresAt() <= System.currentTimeMillis()) throw SlarkAssetAuthorizationFailure.invalid();
        var user = users.findById(principal.userId());
        if (user.isEmpty() || !user.get().isActive() || user.get().isSystemAccount()
                || identities.findByProviderCodeAndSubject("slark", bridge.grant().subject())
                    .filter(identity -> principal.userId().equals(identity.getUserId())).isEmpty())
            throw SlarkAssetAuthorizationFailure.invalid();
        return new BridgeSession(principal.userId(), bridge.grant());
    }

    private Actor resolve(SlarkNamespaceBinding binding, String expectedLocalUserId) {
        var session = resolveSession(expectedLocalUserId);
        var client = clients.getIfAvailable();
        if (client == null) throw SlarkAssetAuthorizationFailure.unavailable();
        try {
            var facts = client.check(session.grant(), binding);
            if (session.grant().expiresAt() <= System.currentTimeMillis()) throw SlarkAssetAuthorizationFailure.invalid();
            return new Actor(session.localUserId(), facts);
        } catch (SlarkBridgeFailure failure) {
            if (failure.status() == 401) throw SlarkAssetAuthorizationFailure.invalid();
            if (failure.status() == 403) throw SlarkAssetAuthorizationFailure.denied();
            throw SlarkAssetAuthorizationFailure.unavailable();
        }
    }
}
