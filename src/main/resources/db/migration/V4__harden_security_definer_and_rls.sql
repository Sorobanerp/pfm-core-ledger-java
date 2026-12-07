-- =============================================================================
-- PFM Core Banking Ledger — V4 Security Hardening (SECURITY DEFINER + DEK Vault)
-- Recreates SECURITY DEFINER functions with immutable search_path = pg_catalog, public
-- and creates public.tenant_encryption_keys for real random-DEK Envelope Encryption.
-- =============================================================================

CREATE OR REPLACE FUNCTION public.current_app_tenant_id() RETURNS UUID
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_tenant TEXT;
BEGIN
    v_tenant := pg_catalog.current_setting('app.current_tenant_id', true);
    IF v_tenant IS NULL OR pg_catalog.btrim(v_tenant) = '' THEN
        RETURN NULL;
    END IF;
    RETURN v_tenant::UUID;
EXCEPTION
    WHEN invalid_text_representation THEN
        RETURN NULL;
END;
$$;

CREATE OR REPLACE FUNCTION public.is_platform_admin() RETURNS BOOLEAN
LANGUAGE plpgsql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_admin TEXT;
BEGIN
    v_admin := pg_catalog.current_setting('app.is_platform_admin', true);
    RETURN pg_catalog.lower(COALESCE(v_admin, 'false')) = 'true';
END;
$$;

CREATE TABLE IF NOT EXISTS public.tenant_encryption_keys (
    tenant_id   UUID        PRIMARY KEY REFERENCES public.tenants(tenant_id) ON DELETE CASCADE,
    wrapped_dek BYTEA       NOT NULL,
    key_version INT         NOT NULL DEFAULT 1,
    status      VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE public.tenant_encryption_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenant_encryption_keys FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS rls_tenant_encryption_keys_isolation ON public.tenant_encryption_keys;
CREATE POLICY rls_tenant_encryption_keys_isolation ON public.tenant_encryption_keys
    FOR ALL
    USING (tenant_id = public.current_app_tenant_id())
    WITH CHECK (tenant_id = public.current_app_tenant_id());

GRANT SELECT, INSERT, UPDATE, DELETE ON public.tenant_encryption_keys TO pfm_app_user;
