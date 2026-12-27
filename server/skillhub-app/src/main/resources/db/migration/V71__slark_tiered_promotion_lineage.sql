-- REQ-20261227-0022 (PR-2): Multi-target tiered promotion lineage & Copy-on-Promote provenance.
-- V68/V69/V70 remain immutable; all structural changes are forward-only here.

ALTER TABLE promotion_request
    ADD COLUMN source_namespace_id BIGINT,
    ADD COLUMN source_scope_kind VARCHAR(32),
    ADD COLUMN target_scope_kind VARCHAR(32);

UPDATE promotion_request p
   SET source_namespace_id = s.namespace_id
  FROM skill s
 WHERE p.source_skill_id = s.id
   AND p.source_namespace_id IS NULL;

ALTER TABLE promotion_request
    ALTER COLUMN source_namespace_id SET NOT NULL,
    ADD CONSTRAINT chk_promotion_source_scope_kind
        CHECK (source_scope_kind IS NULL OR source_scope_kind IN ('personal', 'project', 'organization')),
    ADD CONSTRAINT chk_promotion_target_scope_kind
        CHECK (target_scope_kind IS NULL OR target_scope_kind IN ('project', 'organization', 'public'));

DROP INDEX IF EXISTS idx_promotion_request_version_pending;
CREATE UNIQUE INDEX idx_promotion_request_version_pending
    ON promotion_request(source_version_id, target_namespace_id)
    WHERE status = 'PENDING';

DROP INDEX IF EXISTS uq_promotion_source_pending;
CREATE UNIQUE INDEX uq_promotion_source_pending
    ON promotion_request(source_skill_id, target_namespace_id)
    WHERE status = 'PENDING';

DROP INDEX IF EXISTS uq_promotion_active_initial;
CREATE UNIQUE INDEX uq_promotion_active_initial
    ON promotion_request(source_skill_id, target_namespace_id)
    WHERE request_kind = 'INITIAL'
      AND status = 'APPROVED'
      AND target_skill_id IS NOT NULL;

CREATE INDEX idx_promotion_target_ns_status
    ON promotion_request(target_namespace_id, status, submitted_at DESC, id DESC);

CREATE INDEX idx_promotion_submitter_status
    ON promotion_request(submitted_by, status, submitted_at DESC, id DESC);

ALTER TABLE skill_version
    ADD COLUMN promoted_from_skill_id BIGINT REFERENCES skill(id) ON DELETE SET NULL,
    ADD COLUMN promoted_from_version_id BIGINT REFERENCES skill_version(id) ON DELETE SET NULL,
    ADD COLUMN promoted_from_scope_kind VARCHAR(32),
    ADD COLUMN promoted_by_request_id BIGINT REFERENCES promotion_request(id) ON DELETE SET NULL,
    ADD CONSTRAINT chk_skill_version_promoted_from_scope_kind
        CHECK (promoted_from_scope_kind IS NULL
               OR promoted_from_scope_kind IN ('personal', 'project', 'organization'));

CREATE INDEX idx_skill_version_promoted_from
    ON skill_version(promoted_from_skill_id, promoted_from_version_id)
    WHERE promoted_from_version_id IS NOT NULL;
