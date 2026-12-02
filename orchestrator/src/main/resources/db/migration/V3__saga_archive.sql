-- Finished sagas (COMPLETED / FAILED) older than payments.orchestrator.archive-after are moved here by SagaArchiver
-- so the hot tables stay small. COMPENSATION_FAILED sagas are never archived: they still need an operator.
CREATE TABLE saga_archive (LIKE sagas INCLUDING ALL);
ALTER TABLE saga_archive ADD COLUMN archived_at TIMESTAMPTZ NOT NULL DEFAULT now();

CREATE TABLE saga_steps_archive (LIKE saga_steps INCLUDING ALL);
CREATE INDEX saga_steps_archive_saga_idx ON saga_steps_archive (saga_id, id);

-- the archiver selects by (status, updated_at)
CREATE INDEX sagas_finished_idx ON sagas (updated_at) WHERE status IN ('COMPLETED', 'FAILED');
