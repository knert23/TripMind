ALTER TABLE walks
    ADD COLUMN legs jsonb NOT NULL DEFAULT '[]'::jsonb,
    ADD CONSTRAINT walks_legs_array CHECK (jsonb_typeof(legs) = 'array');
