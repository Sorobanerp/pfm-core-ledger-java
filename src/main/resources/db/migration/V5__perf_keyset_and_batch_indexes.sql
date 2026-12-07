-- ============================================================================
-- Migration: V5__perf_keyset_and_batch_indexes.sql
-- Purpose:   Staff Performance Engineering (Camada 2) — Keyset/Seek Pagination,
--            Index-Only Consolidated Balance, RN01/RN04 Batch & Lookup Indexes
-- ============================================================================

-- 1. Keyset / Seek pagination on ledger_entries:
--    Supports WHERE tenant_id = ? AND (created_at, id) < (?, ?) ORDER BY created_at DESC, id DESC LIMIT ?
CREATE INDEX IF NOT EXISTS idx_ledger_entries_tenant_created_id
    ON public.ledger_entries (tenant_id, created_at DESC, id DESC);

-- 2. Covering index (Index-Only Scan) for consolidated balance aggregation by tenant & direction
CREATE INDEX IF NOT EXISTS idx_ledger_entries_tenant_direction_amount
    ON public.ledger_entries (tenant_id, direction)
    INCLUDE (amount);

-- 3. Fast parent-entry lookup for RN01 installment schedules
CREATE INDEX IF NOT EXISTS idx_installment_schedules_tenant_parent
    ON public.installment_schedules (tenant_id, parent_ledger_entry_id, installment_number);

-- 4. Fast idempotency check by NFC-e access key (RN04)
CREATE INDEX IF NOT EXISTS idx_receipt_items_tenant_access_key
    ON public.receipt_items (tenant_id, access_key);

-- 5. Fast member lookup by email under tenant RLS
CREATE INDEX IF NOT EXISTS idx_tenant_members_tenant_email
    ON public.tenant_members (tenant_id, email);
