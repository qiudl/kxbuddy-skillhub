-- REQ-20261227-0024 (SkillHub Phase 3 / PR-1):
-- Idempotency ledger for migrating legacy KXBuddy workspace skills into project SkillHub namespaces.
CREATE TABLE IF NOT EXISTS public.slark_legacy_skill_migration (
    id               BIGSERIAL PRIMARY KEY,
    namespace_id     BIGINT NOT NULL REFERENCES public.namespace(id) ON DELETE CASCADE,
    project_id       VARCHAR(200) NOT NULL,
    legacy_skill_id  VARCHAR(200) NOT NULL,
    skill_id         BIGINT NOT NULL REFERENCES public.skill(id) ON DELETE CASCADE,
    skill_version_id BIGINT NOT NULL REFERENCES public.skill_version(id) ON DELETE CASCADE,
    slug             VARCHAR(100) NOT NULL,
    version          VARCHAR(64) NOT NULL DEFAULT '1.0.0',
    archive_sha256   VARCHAR(64) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_slark_legacy_skill_migration_ns_legacy UNIQUE (namespace_id, legacy_skill_id)
);

CREATE INDEX IF NOT EXISTS idx_slark_legacy_skill_migration_project
    ON public.slark_legacy_skill_migration (project_id);
