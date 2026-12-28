ALTER TABLE search_jobs
    ADD COLUMN source_trip_id uuid,
    ADD COLUMN request_resource_id uuid;

UPDATE search_jobs SET request_resource_id = conversation_id WHERE request_key IS NOT NULL;

ALTER TABLE search_jobs ADD CONSTRAINT search_jobs_request_resource CHECK (
    (request_key IS NULL AND request_resource_id IS NULL AND source_trip_id IS NULL)
    OR (request_key IS NOT NULL AND request_resource_id IS NOT NULL
        AND request_resource_id = coalesce(source_trip_id, conversation_id))
);

-- ID закладки — историческая ссылка: удаление закладки не удаляет подбор или команду повтора.
DROP INDEX search_jobs_request_idempotency_uq;
CREATE UNIQUE INDEX search_jobs_request_idempotency_uq
    ON search_jobs (request_owner_kind, request_owner_id, request_resource_id, request_key)
    WHERE request_key IS NOT NULL;
