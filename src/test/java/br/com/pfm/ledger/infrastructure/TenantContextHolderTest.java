package br.com.pfm.ledger.infrastructure;

import static org.junit.jupiter.api.Assertions.*;

import br.com.pfm.ledger.domain.AccountHolderType;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TenantContextHolder ScopedValue Unit Tests")
class TenantContextHolderTest {

    @Test
    void shouldReturnEmptyWhenNotBound() {
        Optional<UUID> tenantId = TenantContextHolder.getTenantId();
        assertTrue(tenantId.isEmpty());
        assertThrows(IllegalStateException.class, TenantContextHolder::requireTenantId);
        assertThrows(IllegalStateException.class, TenantContextHolder::requireActorContext);
    }

    @Test
    void shouldPropagateActorWithRunWithActor() {
        UUID expectedTenantId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        AuthenticatedActorContext actor =
                AuthenticatedActorContext.tenantOwner(expectedTenantId, ownerId, AccountHolderType.PF, true);
        AtomicReference<UUID> captured = new AtomicReference<>();

        TenantContextHolder.runWithActor(actor, () -> {
            captured.set(TenantContextHolder.requireTenantId());
            assertEquals(Optional.of(expectedTenantId), TenantContextHolder.getTenantId());
            assertEquals(actor, TenantContextHolder.requireActorContext());
        });

        assertEquals(expectedTenantId, captured.get());
        assertTrue(TenantContextHolder.getTenantId().isEmpty());
    }

    @Test
    void shouldPropagateActorWithCallWithActor() throws Exception {
        UUID expectedTenantId = UUID.randomUUID();
        AuthenticatedActorContext actor =
                AuthenticatedActorContext.tenantOwner(expectedTenantId, UUID.randomUUID(), AccountHolderType.PJ, false);

        String result = TenantContextHolder.callWithActor(actor, () -> {
            assertEquals(expectedTenantId, TenantContextHolder.requireTenantId());
            return "success-" + expectedTenantId;
        });

        assertEquals("success-" + expectedTenantId, result);
        assertTrue(TenantContextHolder.getTenantId().isEmpty());
    }

    @Test
    void shouldValidateNullArguments() {
        AuthenticatedActorContext actor = AuthenticatedActorContext.platformAdmin(UUID.randomUUID());
        assertThrows(NullPointerException.class, () -> TenantContextHolder.runWithActor(null, () -> {}));
        assertThrows(NullPointerException.class, () -> TenantContextHolder.runWithActor(actor, null));
        assertThrows(NullPointerException.class, () -> TenantContextHolder.callWithActor(null, () -> "val"));
        assertThrows(NullPointerException.class, () -> TenantContextHolder.callWithActor(actor, null));
    }
}
