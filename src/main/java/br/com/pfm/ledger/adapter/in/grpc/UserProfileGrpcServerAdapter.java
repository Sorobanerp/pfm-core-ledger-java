package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.application.port.in.UserProfileUseCase;
import br.com.pfm.ledger.application.port.in.UserProfileUseCase.ExportDataResult;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.FamilyMemberProfile;
import br.com.pfm.ledger.domain.FamilyRole;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Inbound gRPC / HTTP Server Adapter for User Profile, Family RBAC & LGPD (US-13).
 * Extracts actor identity, role, and MFA status exclusively from verified {@link AuthenticatedActorContext}
 * and redacts {@code invitationToken} from standard member listing/query responses.
 */
@RestController
@RequestMapping("/pfm.v1.UserProfileService")
public class UserProfileGrpcServerAdapter {

    private final UserProfileUseCase profileUseCase;
    private final ExecutorService virtualExecutor;

    public UserProfileGrpcServerAdapter(UserProfileUseCase profileUseCase) {
        this.profileUseCase = Objects.requireNonNull(profileUseCase, "profileUseCase must not be null");
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    /** Standard member projection WITHOUT invitationToken (prevents token leakage on list/read). */
    public record FamilyMemberResponse(
            UUID id,
            UUID tenantId,
            String userSubject,
            String email,
            String fullName,
            FamilyRole role,
            Money spendingAllowance,
            String status,
            Instant invitationExpiresAt,
            Instant createdAt,
            Instant updatedAt
    ) {
        public static FamilyMemberResponse from(FamilyMemberProfile p) {
            return new FamilyMemberResponse(
                    p.getId(), p.getTenantId(), p.getUserSubject(), p.getEmail(), p.getFullName(),
                    p.getRole(), p.getSpendingAllowance(), p.getStatus(), p.getInvitationExpiresAt(),
                    p.getCreatedAt(), p.getUpdatedAt()
            );
        }
    }

    /** Dedicated invite response exposing invitationToken solely for transactional dispatch. */
    public record InviteFamilyMemberResponse(
            FamilyMemberResponse member,
            String invitationToken
    ) {
        public static InviteFamilyMemberResponse from(FamilyMemberProfile p) {
            return new InviteFamilyMemberResponse(FamilyMemberResponse.from(p), p.getInvitationToken());
        }
    }

    private AuthenticatedActorContext resolveVerifiedActor() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            return AuthenticatedActorGrpcInterceptor.verifyHttpRequestActor(servletAttrs.getRequest(), false);
        }
        return TenantContextHolder.getActorContext().orElse(null);
    }

    private <T> T executeInVerifiedScope(UUID fallbackTenantId, Callable<T> action) throws Exception {
        AuthenticatedActorContext verifiedActor = resolveVerifiedActor();
        Future<T> future = virtualExecutor.submit(() -> {
            if (verifiedActor != null) {
                return TenantContextHolder.callWithActor(verifiedActor, action);
            }
            return TenantContextHolder.callWithTenant(fallbackTenantId, action);
        });
        return future.get();
    }

    public record GetUserProfileCommand(UUID tenantId, String userSubject) {}

    @PostMapping("/GetUserProfile")
    public FamilyMemberResponse getUserProfile(@RequestBody GetUserProfileCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        FamilyMemberProfile profile = executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.getUserProfile(effectiveTenant, command.userSubject()));
        return FamilyMemberResponse.from(profile);
    }

    public record UpdateUserProfileCommand(UUID tenantId, String userSubject, String fullName) {}

    @PostMapping("/UpdateUserProfile")
    public FamilyMemberResponse updateUserProfile(@RequestBody UpdateUserProfileCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        FamilyMemberProfile profile = executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.updateUserProfile(effectiveTenant, command.userSubject(), command.fullName()));
        return FamilyMemberResponse.from(profile);
    }

    public record ListFamilyMembersCommand(UUID tenantId) {}
    public record ListFamilyMembersResponseDTO(List<FamilyMemberResponse> members) {}

    @PostMapping("/ListFamilyMembers")
    public ListFamilyMembersResponseDTO listFamilyMembers(@RequestBody ListFamilyMembersCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        List<FamilyMemberResponse> members = executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.listFamilyMembers(effectiveTenant).stream()
                        .map(FamilyMemberResponse::from)
                        .toList());
        return new ListFamilyMembersResponseDTO(members);
    }

    public record InviteFamilyMemberCommand(UUID tenantId, String email, String fullName, String role, String spendingAllowance) {}

    @PostMapping("/InviteFamilyMember")
    public InviteFamilyMemberResponse inviteFamilyMember(@RequestBody InviteFamilyMemberCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        FamilyRole role = FamilyRole.valueOf(command.role());
        Money allowance = Money.of(command.spendingAllowance() != null ? command.spendingAllowance() : "0.0000", "BRL");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        FamilyMemberProfile invited = executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.inviteFamilyMember(effectiveTenant, command.email(), command.fullName(), role, allowance));
        return InviteFamilyMemberResponse.from(invited);
    }

    public record RemoveFamilyMemberCommand(UUID tenantId, UUID memberId) {}
    public record RemoveFamilyMemberResponseDTO(UUID tenantId, UUID memberId, boolean removed) {}

    @PostMapping("/RemoveFamilyMember")
    public RemoveFamilyMemberResponseDTO removeFamilyMember(@RequestBody RemoveFamilyMemberCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        boolean removed = executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.removeFamilyMember(effectiveTenant, command.memberId()));
        return new RemoveFamilyMemberResponseDTO(effectiveTenant, command.memberId(), removed);
    }

    public record GetCategoryBudgetsCommand(UUID tenantId) {}
    public record GetCategoryBudgetsResponseDTO(List<CategoryBudgetRule> budgets) {}

    @PostMapping("/GetCategoryBudgets")
    public GetCategoryBudgetsResponseDTO getCategoryBudgets(@RequestBody GetCategoryBudgetsCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        List<CategoryBudgetRule> budgets = executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.getCategoryBudgets(effectiveTenant));
        return new GetCategoryBudgetsResponseDTO(budgets);
    }

    public record SetCategoryBudgetCommand(UUID tenantId, String categoryId, String categoryName, String monthlyCap, int thresholdPercentage) {}

    @PostMapping("/SetCategoryBudget")
    public CategoryBudgetRule setCategoryBudget(@RequestBody SetCategoryBudgetCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        Money cap = Money.of(command.monthlyCap(), "BRL");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        return executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.setCategoryBudget(effectiveTenant, command.categoryId(), command.categoryName(), cap, command.thresholdPercentage()));
    }

    public record SetCardPdfPasswordCommand(UUID tenantId, UUID cardId, String password) {}
    public record SetCardPdfPasswordResponseDTO(UUID tenantId, UUID cardId, boolean stored) {}

    @PostMapping("/SetCardPdfPassword")
    public SetCardPdfPasswordResponseDTO setCardPdfPassword(@RequestBody SetCardPdfPasswordCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        boolean stored = executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.setCardPdfPassword(effectiveTenant, command.cardId(), command.password()));
        return new SetCardPdfPasswordResponseDTO(effectiveTenant, command.cardId(), stored);
    }

    public record ExportUserDataCommand(UUID tenantId, UUID userId, String format) {}

    @PostMapping("/ExportUserData")
    public ExportDataResult exportUserData(@RequestBody ExportUserDataCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        UUID effectiveUserId = actor != null ? actor.actorUserId() : command.userId();
        return executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.exportUserData(effectiveTenant, effectiveUserId, command.format() != null ? command.format() : "JSON"));
    }

    public record RequestCryptoShreddingCommand(UUID tenantId, UUID userId, String confirmationPhrase, String mfaToken) {}

    @PostMapping("/RequestCryptoShredding")
    public LgpdErasureRecord requestCryptoShredding(@RequestBody RequestCryptoShreddingCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        UUID effectiveUserId = actor != null ? actor.actorUserId() : command.userId();
        return executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.requestCryptoShredding(effectiveTenant, effectiveUserId, command.confirmationPhrase(), command.mfaToken()));
    }
}
