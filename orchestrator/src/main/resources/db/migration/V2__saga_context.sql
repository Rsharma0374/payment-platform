-- The transfer details every command needs, captured when the saga starts (TransferAccepted payload).
ALTER TABLE sagas ADD COLUMN context JSONB NOT NULL DEFAULT '{}'::jsonb;

-- saga_active gauge: only non-terminal sagas.
CREATE INDEX sagas_active_idx ON sagas (status) WHERE status IN ('RUNNING', 'PAUSED', 'COMPENSATING');
