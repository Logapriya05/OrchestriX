-- Consumer-side deduplication for the Kafka path. Kafka delivers at least once, so the same
-- event can arrive twice (producer retry, consumer rebalance). A consumer records
-- (consumer_name, event_id) before acting; a second insert of the same pair is a duplicate.
CREATE TABLE inbox_events (
    consumer_name VARCHAR(100) NOT NULL,
    event_id      BIGINT       NOT NULL,
    event_type    VARCHAR(60)  NOT NULL,
    processed_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_name, event_id)
);
