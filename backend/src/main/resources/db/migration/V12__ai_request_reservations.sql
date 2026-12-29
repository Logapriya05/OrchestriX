-- A model call is written down before it starts, as PENDING at its highest possible price, so that
-- calls running at the same time count against the daily AI budget (ADR-048).
ALTER TABLE ai_requests
    DROP CONSTRAINT ai_requests_status_check,
    ADD CONSTRAINT ai_requests_status_check CHECK (status IN ('PENDING', 'SUCCESS', 'ERROR'));
