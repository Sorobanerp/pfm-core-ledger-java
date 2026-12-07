package br.com.pfm.ledger.adapter.in.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import br.com.pfm.ledger.adapter.in.grpc.TenantAdminGrpcServerAdapter.ChangeTenantPlanCommand;
import br.com.pfm.ledger.adapter.in.grpc.TenantAdminGrpcServerAdapter.GetPlatformMetricsCommand;
import br.com.pfm.ledger.adapter.in.grpc.TenantAdminGrpcServerAdapter.ListTenantsRequestCommand;
import br.com.pfm.ledger.adapter.in.grpc.TenantAdminGrpcServerAdapter.UpdateSubscriptionStatusCommand;
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter.ExportUserDataCommand;
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter.GetCategoryBudgetsCommand;
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter.GetUserProfileCommand;
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter.RequestCryptoShreddingCommand;
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter.SetCardPdfPasswordCommand;
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter.SetCategoryBudgetCommand;
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter.UpdateUserProfileCommand;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.PlatformMetricsDTO;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.TenantSummaryDTO;
import br.com.pfm.ledger.application.port.in.UserProfileUseCase;
import br.com.pfm.ledger.application.port.in.UserProfileUseCase.ExportDataResult;
import br.com.pfm.ledger.domain.AccountHolderProfile;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.SubscriptionPlan;
import br.com.pfm.ledger.domain.SubscriptionStatus;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class TenantAdminAndUserProfileGrpcAdapterUnitTest {

    @Test
    void shouldDelegateAllTenantAdminRpcEndpoints() throws Exception {
        TenantAdminUseCase useCase = mock(TenantAdminUseCase.class);
        TenantAdminGrpcServerAdapter adapter = new TenantAdminGrpcServerAdapter(useCase);

        UUID tenantId = UUID.randomUUID();
        TenantSummaryDTO summary = new TenantSummaryDTO(
                tenantId, "Conta PJ", AccountHolderType.PJ, SubscriptionPlan.BUSINESS_PJ,
                SubscriptionStatus.ACTIVE, 20, 100, 0, Instant.now(), Instant.now()
        );
        when(useCase.listTenants(anyInt(), any(), any(), any())).thenReturn(List.of(summary));
        when(useCase.changeTenantPlan(any(), any())).thenReturn(summary);
        when(useCase.updateSubscriptionStatus(any(), any(), any())).thenReturn(summary);
        when(useCase.getPlatformMetrics(any())).thenReturn(new PlatformMetricsDTO(10, 8, 1, 1, 0, 1000L, 120L, 12L, Instant.now()));

        ResponseStatusException unauth = assertThrows(ResponseStatusException.class,
                () -> adapter.listTenants(new ListTenantsRequestCommand(10, "", "", "")));
        assertEquals(HttpStatus.UNAUTHORIZED, unauth.getStatusCode());

        AuthenticatedActorContext nonAdmin = AuthenticatedActorContext.tenantOwner(tenantId, UUID.randomUUID(), AccountHolderType.PF, true);
        ResponseStatusException forbidden = TenantContextHolder.callWithActor(nonAdmin, () ->
                assertThrows(ResponseStatusException.class,
                        () -> adapter.listTenants(new ListTenantsRequestCommand(10, "", "", ""))));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

        AuthenticatedActorContext admin = AuthenticatedActorContext.platformAdmin(UUID.randomUUID());
        TenantContextHolder.callWithActor(admin, () -> {
            assertEquals(1, adapter.listTenants(new ListTenantsRequestCommand(10, "", "", "")).totalCount());
            assertEquals(1, adapter.listTenants(null).totalCount());
            assertEquals(tenantId, adapter.changeTenantPlan(new ChangeTenantPlanCommand(tenantId, "BUSINESS_PJ")).tenantId());
            assertEquals(tenantId, adapter.updateSubscriptionStatus(new UpdateSubscriptionStatusCommand(tenantId, "ACTIVE", "ok")).tenantId());
            assertEquals(10, adapter.getPlatformMetrics(new GetPlatformMetricsCommand("30d")).totalTenants());
            assertEquals(10, adapter.getPlatformMetrics(null).totalTenants());
            return null;
        });
    }

    @Test
    void shouldDelegateAllUserProfileRpcEndpoints() throws Exception {
        UserProfileUseCase useCase = mock(UserProfileUseCase.class);
        UserProfileGrpcServerAdapter adapter = new UserProfileGrpcServerAdapter(useCase);

        UUID tenantId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID cardId = UUID.randomUUID();
        AccountHolderProfile profile = new AccountHolderProfile(
                ownerId, tenantId, ownerId, AccountHolderType.PF, "hash-cpf",
                "a@b.com", "Ana", "ACTIVE", Instant.now(), Instant.now()
        );
        CategoryBudgetRule budget = new CategoryBudgetRule(
                UUID.randomUUID(), tenantId, "ALIMENTACAO", "Alimentação",
                Money.of("1500.0000", "BRL"), 80, Instant.now(), Instant.now()
        );
        ExportDataResult export = new ExportDataResult(tenantId, "exp-1", "https://s3/exp-1.json", Instant.now(), "abc");
        LgpdErasureRecord erasure = LgpdErasureRecord.initiate(tenantId, ownerId, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA");

        when(useCase.getUserProfile(any(), anyString())).thenReturn(profile);
        when(useCase.updateUserProfile(any(), anyString(), anyString(), any())).thenReturn(profile);
        when(useCase.getCategoryBudgets(any())).thenReturn(List.of(budget));
        when(useCase.setCategoryBudget(any(), anyString(), anyString(), any(), anyInt())).thenReturn(budget);
        when(useCase.setCardPdfPassword(any(), any(), anyString())).thenReturn(true);
        when(useCase.exportUserData(any(), any(), anyString())).thenReturn(export);
        when(useCase.requestCryptoShredding(any(), any(), anyString(), anyString())).thenReturn(erasure);

        AuthenticatedActorContext ownerActor = AuthenticatedActorContext.tenantOwner(tenantId, ownerId, AccountHolderType.PF, true);
        TenantContextHolder.callWithActor(ownerActor, () -> {
            assertEquals(ownerId, adapter.getUserProfile(new GetUserProfileCommand(tenantId, "sub-1")).id());
            assertEquals(ownerId, adapter.updateUserProfile(new UpdateUserProfileCommand(tenantId, "sub-1", "Ana Silva", "PJ")).id());
            assertEquals(1, adapter.getCategoryBudgets(new GetCategoryBudgetsCommand(tenantId)).budgets().size());
            assertEquals("ALIMENTACAO", adapter.setCategoryBudget(new SetCategoryBudgetCommand(tenantId, "ALIMENTACAO", "Alimentação", "1500.0000", 80)).getCategoryId());
            assertTrue(adapter.setCardPdfPassword(new SetCardPdfPasswordCommand(tenantId, cardId, "secret123")).stored());
            assertEquals("exp-1", adapter.exportUserData(new ExportUserDataCommand(tenantId, ownerId, "JSON")).exportId());
            assertEquals(tenantId, adapter.requestCryptoShredding(new RequestCryptoShreddingCommand(tenantId, ownerId, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "123456")).getTenantId());
            return null;
        });
    }
}
