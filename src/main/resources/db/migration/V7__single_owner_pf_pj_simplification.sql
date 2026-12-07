-- =============================================================================
-- Migration: V7__single_owner_pf_pj_simplification.sql
-- Purpose:   Consolidate PFM domain to Single-Owner (PF / PJ) account holders.
--            1. Adds holder_type ('PF' | 'PJ') and document_hash to public.tenants
--            2. Drops family/invitation columns from public.tenant_members
--            3. Updates subscriptions plan/status check constraints for BUSINESS_PJ & CRYPTO_SHREDDED
-- =============================================================================

ALTER TABLE public.tenants
    ADD COLUMN IF NOT EXISTS holder_type VARCHAR(2) NOT NULL DEFAULT 'PF'
        CHECK (holder_type IN ('PF', 'PJ'));

ALTER TABLE public.tenants
    ADD COLUMN IF NOT EXISTS document_hash VARCHAR(64) NOT NULL DEFAULT '';

ALTER TABLE public.tenant_members
    DROP COLUMN IF EXISTS invitation_token,
    DROP COLUMN IF EXISTS invitation_expires_at,
    DROP COLUMN IF EXISTS spending_allowance;

ALTER TABLE public.subscriptions
    DROP CONSTRAINT IF EXISTS subscriptions_plan_check;

UPDATE public.tenants SET plan = 'BUSINESS_PJ' WHERE plan = 'FAMILY_PLUS';
UPDATE public.subscriptions SET plan = 'BUSINESS_PJ' WHERE plan = 'FAMILY_PLUS';

ALTER TABLE public.subscriptions
    ADD CONSTRAINT subscriptions_plan_check
        CHECK (plan IN ('FREE', 'INDIVIDUAL_PRO', 'BUSINESS_PJ'));

ALTER TABLE public.subscriptions
    DROP CONSTRAINT IF EXISTS subscriptions_status_check;

ALTER TABLE public.subscriptions
    ADD CONSTRAINT subscriptions_status_check
        CHECK (status IN ('TRIAL', 'ACTIVE', 'PAST_DUE', 'SUSPENDED', 'CRYPTO_SHREDDED'));
