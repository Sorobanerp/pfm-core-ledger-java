-- =============================================================================
-- Migration: V6__security_definer_and_rls_hardening.sql
-- Purpose:   Incremental hardening for already-initialized PostgreSQL 16 DBs:
--            1. Locks search_path = pg_catalog, public on all SECURITY DEFINER functions
--            2. Enforces least-privilege EXECUTE grants (REVOKE FROM PUBLIC)
--            3. Reaffirms fail-closed schema-qualified RLS policies on core tables
-- =============================================================================

ALTER FUNCTION public.current_app_tenant_id() SET search_path = pg_catalog, public;
ALTER FUNCTION public.is_platform_admin() SET search_path = pg_catalog, public;

REVOKE ALL ON FUNCTION public.current_app_tenant_id() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.current_app_tenant_id() TO pfm_app_user;

REVOKE ALL ON FUNCTION public.is_platform_admin() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.is_platform_admin() TO pfm_app_user;

DROP POLICY IF EXISTS rls_ledger_entries_isolation ON public.ledger_entries;
CREATE POLICY rls_ledger_entries_isolation ON public.ledger_entries
    FOR ALL
    TO pfm_app_user
    USING (tenant_id = public.current_app_tenant_id())
    WITH CHECK (tenant_id = public.current_app_tenant_id());

DROP POLICY IF EXISTS rls_tenant_members_isolation ON public.tenant_members;
CREATE POLICY rls_tenant_members_isolation ON public.tenant_members
    FOR ALL
    TO pfm_app_user
    USING (tenant_id = public.current_app_tenant_id())
    WITH CHECK (tenant_id = public.current_app_tenant_id());

DROP POLICY IF EXISTS rls_tenant_encryption_keys_isolation ON public.tenant_encryption_keys;
CREATE POLICY rls_tenant_encryption_keys_isolation ON public.tenant_encryption_keys
    FOR ALL
    TO pfm_app_user
    USING (tenant_id = public.current_app_tenant_id())
    WITH CHECK (tenant_id = public.current_app_tenant_id());
