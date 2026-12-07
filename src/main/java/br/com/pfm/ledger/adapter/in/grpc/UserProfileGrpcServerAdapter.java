package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.application.port.in.UserProfileUseCase;
import br.com.pfm.ledger.application.port.in.UserProfileUseCase.ExportDataResult;
import br.com.pfm.ledger.domain.AccountHolderProfile;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/**
 * Inbound gRPC / HTTP Server Adapter for Single-Owner (PF / PJ) Account Profile, Budgets & LGPD.
 * Extracts owner identity, holder type, and MFA status exclusively from verified {@link AuthenticatedActorContext}.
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

    private AuthenticatedActorContext resolveVerifiedActor() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            return AuthenticatedActorGrpcInterceptor.verifyHttpRequestActor(servletAttrs.getRequest(), false);
        }
        return TenantContextHolder.currentActor()
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.UNAUTHORIZED, "Missing cryptographic authentication token"));
    }

    private <T> T executeInVerifiedScope(UUID fallbackTenantId, Callable<T> action) throws Exception {
        AuthenticatedActorContext verifiedActor = resolveVerifiedActor();
        Future<T> future = virtualExecutor.submit(() -> TenantContextHolder.callWithActor(verifiedActor, action));
        return future.get();
    }

    public record GetUserProfileCommand(UUID tenantId, String userSubject) {}

    @PostMapping("/GetUserProfile")
    public AccountHolderProfile getUserProfile(@RequestBody GetUserProfileCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        return executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.getUserProfile(effectiveTenant, command.userSubject()));
    }

    public record UpdateUserProfileCommand(UUID tenantId, String userSubject, String displayName, String holderType) {}

    @PostMapping("/UpdateUserProfile")
    public AccountHolderProfile updateUserProfile(@RequestBody UpdateUserProfileCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        AccountHolderType holderType = command.holderType() != null && !command.holderType().isBlank()
                ? AccountHolderType.fromStringOrDefault(command.holderType())
                : null;
        return executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.updateUserProfile(effectiveTenant, command.userSubject(), command.displayName(), holderType));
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

    public record ExportUserDataCommand(UUID tenantId, UUID ownerUserId, String format) {}

    @PostMapping("/ExportUserData")
    public ExportDataResult exportUserData(@RequestBody ExportUserDataCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        UUID effectiveOwnerId = actor != null ? actor.ownerUserId() : command.ownerUserId();
        return executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.exportUserData(effectiveTenant, effectiveOwnerId, command.format() != null ? command.format() : "JSON"));
    }

    public record RequestCryptoShreddingCommand(UUID tenantId, UUID ownerUserId, String confirmationPhrase, String mfaToken) {}

    @PostMapping("/RequestCryptoShredding")
    public LgpdErasureRecord requestCryptoShredding(@RequestBody RequestCryptoShreddingCommand command) throws Exception {
        Objects.requireNonNull(command, "command must not be null");
        AuthenticatedActorContext actor = resolveVerifiedActor();
        UUID effectiveTenant = actor != null && actor.tenantId() != null ? actor.tenantId() : command.tenantId();
        UUID effectiveOwnerId = actor != null ? actor.ownerUserId() : command.ownerUserId();
        return executeInVerifiedScope(effectiveTenant, () ->
                profileUseCase.requestCryptoShredding(effectiveTenant, effectiveOwnerId, command.confirmationPhrase(), command.mfaToken()));
    }
}
