-- One row per email task, written before the provider is called. It is what stops a retry, a
-- crash recovery or an operator retry from sending the same email twice (EmailDeliveryLedger).
CREATE TABLE email_deliveries (
    task_execution_id   BIGINT      PRIMARY KEY REFERENCES task_executions (id),
    -- Sent to the provider as its Idempotency-Key. Random rather than derived from the task id, so
    -- a recreated database cannot reuse a key that the provider still remembers.
    provider_key        UUID        NOT NULL,
    -- IN_FLIGHT = may or may not have been sent. NOT_SENT = the provider certainly refused it.
    status              VARCHAR(20) NOT NULL CHECK (status IN ('IN_FLIGHT', 'NOT_SENT', 'SENT')),
    tries               INT         NOT NULL DEFAULT 1,
    -- When this provider_key was first used. The provider forgets keys after 24 hours.
    first_attempt_at    TIMESTAMPTZ NOT NULL,
    last_attempt_at     TIMESTAMPTZ NOT NULL,
    provider_message_id VARCHAR(100),
    sent_at             TIMESTAMPTZ,
    CONSTRAINT ck_sent_has_time CHECK (status <> 'SENT' OR sent_at IS NOT NULL)
);
