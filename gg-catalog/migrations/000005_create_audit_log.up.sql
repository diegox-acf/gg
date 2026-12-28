-- Append-only record of admin changes, written in the same transaction as the change (ADR-024).
CREATE TABLE IF NOT EXISTS audit_log (
    id           BIGSERIAL    PRIMARY KEY,
    occurred_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    actor_id     VARCHAR(255) NOT NULL,              -- Keycloak user id
    actor_email  VARCHAR(255),                       -- as it was at the time
    action       VARCHAR(100) NOT NULL,              -- product.updated/image.deleted/...
    entity_type  VARCHAR(50)  NOT NULL,              -- 'product'
    entity_id    BIGINT       NOT NULL,              -- products.id; no FK, the record outlives the product
    entity_label TEXT         NOT NULL,              -- product name at the time
    details      JSONB        NOT NULL DEFAULT '{}',
    trace_id     VARCHAR(32)                         -- W3C trace id for correlation
);

CREATE INDEX IF NOT EXISTS idx_audit_log_entity ON audit_log (entity_type, entity_id, id DESC);
