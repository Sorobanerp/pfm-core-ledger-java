# Changelog — `pfm-core-ledger-java`

Todas as alterações notáveis neste repositório são documentadas neste arquivo seguindo o padrão [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/) e versionamento semântico [SemVer 2.0.0](https://semver.org/lang/pt-BR/).

---

## [Unreleased]

---

## [2.1.0] - 2026-12-07

### Security
- **Validação JWT East-West Ampliada (`AuthenticatedActorGrpcInterceptor.java`):** Adicionada verificação criptográfica de `nbf` (com leeway de 30s), `iss` (`JWT_ISSUER`) e `aud` (`JWT_AUDIENCE`) além de assinatura HS256 e `exp`, mantendo modo fail-closed.
- **CI/CD Supply Chain (`.github/workflows/ci.yml`):** Pinning do workflow reutilizável por commit SHA de 40 caracteres.

---

## [2.0.1] - 2026-12-06

### Security
- **Eliminação física de sinks não autenticados:** Removidos definitivamente `callWithTenant`, `runWithTenant`, `callAsPlatformAdmin` e `runAsPlatformAdmin` de `TenantContextHolder` (`0` ocorrências em `src/`), mantendo exclusivamente `callWithActor` / `runWithActor` via `ScopedValue<AuthenticatedActorContext>`.
- Endurecidos `CoreLedgerGrpcServerAdapter`, `LedgerOperationsRestController` e `UserProfileGrpcServerAdapter` exigindo `AuthenticatedActorContext` criptograficamente verificado (`401 Unauthorized` / `403 Forbidden` em divergência de `tenantId`).
- Bloqueio ativo de leitura de `ledger_entries` (`PostgresRlsLedgerRepositoryAdapter`) e publicação de `outbox_events` (`OutboxRelayScheduler`) para tenants `CRYPTO_SHREDDED`, além de exigência de `PLATFORM_ADMIN` em `PostgresRlsTenantSubscriptionAdapter.bootstrapTenant`.

---

## [2.0.0] - 2026-12-06

### Breaking Changes
- **Domínio Single-Owner (PF / PJ):** Removidos completamente `FamilyMemberProfile`, `FamilyRole`, endpoints de família/convites (`ListFamilyMembers`, `InviteFamilyMember`, `RemoveFamilyMember`), `spending_allowance`, `invitation_token` e `max_members`.
- Consolidado `AccountHolderProfile` (record imutável Java 25), `AccountHolderType` (`PF` | `PJ`), `SubscriptionPlan` (`FREE`, `INDIVIDUAL_PRO`, `BUSINESS_PJ`) e `AuthenticatedActorContext(tenantId, ownerUserId, holderType, platformAdmin, mfaVerified)`.
- Migration Flyway `V7__single_owner_pf_pj_simplification.sql` adicionando `holder_type` (`PF`/`PJ`) e `document_hash` em `public.tenants` e removendo colunas legadas de convites/família em `public.tenant_members`.

---

## [1.0.4] - 2026-12-06

### Security
- Remediação integral dos achados High/Medium/Low do Aikido (`V6__security_definer_and_rls_hardening.sql`, digests imutáveis `@sha256:` no `Dockerfile`, `lz4-java 1.12.1`, máquina de estados terminal no `ReceiptReconciliationEngine` e autenticação criptográfica no `TenantAdminGrpcServerAdapter`).

---

## [0.2.0] - 2026-11-20

### Added
- Regras de negócio `US-12` (SaaS Admin sem PII) e `US-13` (Gestão Familiar RBAC, Exportação LGPD e Crypto-Shredding) implementadas no núcleo hexagonal.

### Changed
- Alinhamento com a arquitetura **PFM Core Banking V3.0 (Production-Ready FinOps & Multi-Cloud)**.

### Security
- Aplicação estrita de políticas Zero-Trust (OIDC sem chaves estáticas, Trivy/Semgrep/Gitleaks gates e isolamento por tenant).

### Infrastructure
- Instrumentação OpenTelemetry OTLP e cobertura de testes elevada para Quality Gate $\ge 95\%$.

---

## [0.1.0] - 2026-11-15

### Added
- Estrutura inicial do repositório `pfm-core-ledger-java`, pipelines GitHub Actions e integração ao ecossistema Gitflow `Sorobanerp`.
