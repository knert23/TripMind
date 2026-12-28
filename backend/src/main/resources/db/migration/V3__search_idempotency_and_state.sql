ALTER TABLE search_jobs
    ADD COLUMN request_owner_kind varchar(7),
    ADD COLUMN request_owner_id uuid,
    ADD COLUMN request_key uuid,
    ADD COLUMN request_body jsonb,
    ADD COLUMN nearest_total_amount numeric(19, 2),
    ADD CONSTRAINT search_jobs_request_fields CHECK (
        num_nonnulls(request_owner_kind, request_owner_id, request_key, request_body) = 0
        OR (num_nonnulls(request_owner_kind, request_owner_id, request_key, request_body) = 4
            AND request_owner_kind IN ('ACCOUNT', 'GUEST') AND jsonb_typeof(request_body) = 'object')
    ),
    ADD CONSTRAINT search_jobs_nearest_above_budget CHECK (
        nearest_total_amount IS NULL OR nearest_total_amount > budget_amount
    );

CREATE UNIQUE INDEX search_jobs_request_idempotency_uq
    ON search_jobs (conversation_id, request_owner_kind, request_owner_id, request_key)
    WHERE request_key IS NOT NULL;
