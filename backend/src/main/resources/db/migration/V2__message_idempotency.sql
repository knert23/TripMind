ALTER TABLE messages
    ADD COLUMN request_owner_kind varchar(7),
    ADD COLUMN request_owner_id uuid,
    ADD COLUMN request_key uuid,
    ADD COLUMN request_body jsonb,
    ADD CONSTRAINT messages_request_fields CHECK (
        num_nonnulls(request_owner_kind, request_owner_id, request_key, request_body) = 0
        OR (num_nonnulls(request_owner_kind, request_owner_id, request_key, request_body) = 4
            AND request_owner_kind IN ('ACCOUNT', 'GUEST')
            AND jsonb_typeof(request_body) = 'object'
            AND role = 'ASSISTANT'
            AND context_snapshot IS NOT NULL)
    );

CREATE UNIQUE INDEX messages_request_idempotency_uq
    ON messages (conversation_id, request_owner_kind, request_owner_id, request_key)
    WHERE request_key IS NOT NULL;
