CREATE TABLE place_registry (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'
        AND payload->>'version' = '1'
        AND jsonb_typeof(payload->'countries') = 'array'
        AND jsonb_typeof(payload->'cities') = 'array')
);
INSERT INTO place_registry (payload) VALUES ('{"version":1,"countries":[],"cities":[]}'::jsonb);
