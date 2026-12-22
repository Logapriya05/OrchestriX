-- Sample published workflows for the public demo (only loaded by the "demo" profile).
-- DemoProfileIT checks that each definition passes the same validation as one created in the app.
WITH sample (name, description, definition) AS (
    VALUES
    ('Weather alert with approval',
     'Retries a flaky service, then waits for a person to approve the message.',
     '{"schemaVersion": 1, "tasks": [
        {"id": "fetch", "type": "http.mock", "params": {"endpoint": "weather", "city": "Chennai"}},
        {"id": "shout", "type": "text.transform", "params": {"operation": "UPPERCASE", "inputFrom": "fetch"}, "dependsOn": ["fetch"]},
        {"id": "flaky", "type": "http.mock", "params": {"endpoint": "flaky"}, "maxAttempts": 3},
        {"id": "notify", "type": "notify.mock", "params": {"channel": "SLACK", "inputFrom": "shout"}, "dependsOn": ["shout", "flaky"]}
      ]}'::jsonb),
    ('Convert 250 USD to INR',
     'Passes an exchange rate from one task to the next. Finishes without approval.',
     '{"schemaVersion": 1, "tasks": [
        {"id": "rate", "type": "http.mock", "params": {"endpoint": "exchange-rate", "from": "USD", "to": "INR"}},
        {"id": "convert", "type": "math.arithmetic", "params": {"operation": "MULTIPLY", "operands": [250], "inputFrom": "rate"}, "dependsOn": ["rate"]}
      ]}'::jsonb),
    ('Provider outage',
     'Always fails after its retries, to show the Operations page and operator retry.',
     '{"schemaVersion": 1, "tasks": [
        {"id": "call", "type": "http.mock", "params": {"endpoint": "unavailable"}, "maxAttempts": 2}
      ]}'::jsonb)
), created AS (
    INSERT INTO workflow_definitions (workspace_id, name, description, created_by)
    SELECT 1, name, description, 1 FROM sample
    RETURNING id, name
)
INSERT INTO workflow_versions (workflow_id, version_number, definition_json, schema_version, status,
                               created_by, validated_at, published_at)
SELECT created.id, 1, sample.definition, 1, 'PUBLISHED', 1, now(), now()
FROM created JOIN sample USING (name);
