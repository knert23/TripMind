-- Запускается smoke_postgres.py только на временной БД. Данные откатываются.
BEGIN;

DO $$
DECLARE
    owner_id constant uuid := '10000000-0000-0000-0000-000000000001';
    other_id constant uuid := '10000000-0000-0000-0000-000000000002';
    chat_id constant uuid := '20000000-0000-0000-0000-000000000001';
    other_chat_id constant uuid := '20000000-0000-0000-0000-000000000002';
    job_id constant uuid := '30000000-0000-0000-0000-000000000001';
    offer_id constant uuid := '40000000-0000-0000-0000-000000000001';
    trip_id constant uuid := '50000000-0000-0000-0000-000000000001';
    at_time constant timestamptz := '2026-12-21 01:00:00+00';
    criteria_doc constant jsonb := '{"originCityId":"RU:MOS","destinationCityId":"TR:IST","outboundDate":"2027-06-10","returnDate":"2027-06-17","adults":2,"budget":{"amount":1200,"currency":"USD"},"stayTypes":["HOTEL"]}';
    price_doc constant jsonb := '{"status":"COMPLETE","total":{"amount":950,"currency":"USD"},"exchangeRates":[]}';
    option_doc constant jsonb := jsonb_build_object('id', offer_id, 'title', 'Minimum cost', 'price', price_doc, 'checkedAt', at_time);
    walk_doc constant jsonb := '{"stops":[],"distanceMeters":1200,"walkingSeconds":900,"weather":[],"warnings":[]}';
    violated text;
BEGIN
    INSERT INTO users (id, email, password_hash, created_at) VALUES
        (owner_id, 'owner@example.test', 'smoke-placeholder', at_time),
        (other_id, 'other@example.test', 'smoke-placeholder', at_time);

    BEGIN
        INSERT INTO users VALUES (gen_random_uuid(), 'OWNER@example.test', 'smoke-placeholder', at_time);
        RAISE EXCEPTION 'Case-insensitive duplicate email was accepted';
    EXCEPTION WHEN unique_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        IF violated <> 'users_email_ci_uq' THEN RAISE; END IF;
    END;

    INSERT INTO conversations (id, user_id, title, created_at) VALUES
        (chat_id, owner_id, 'Istanbul trip', at_time),
        (other_chat_id, other_id, 'Second conversation', at_time);
    INSERT INTO conversations (id, guest_session_id, title, created_at)
        VALUES (gen_random_uuid(), gen_random_uuid(), 'Guest conversation', at_time);

    BEGIN
        INSERT INTO conversations (id, user_id, guest_session_id, title, created_at)
            VALUES (gen_random_uuid(), owner_id, gen_random_uuid(), 'Invalid owner', at_time);
        RAISE EXCEPTION 'A conversation with two owners was accepted';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        IF violated <> 'conversations_owner_xor' THEN RAISE; END IF;
    END;

    INSERT INTO messages (id, conversation_id, sequence, role, text, created_at, context_snapshot, search_id)
        VALUES (gen_random_uuid(), chat_id, 1, 'USER', 'Trip', at_time, option_doc, job_id);
    INSERT INTO messages (id, conversation_id, sequence, role, text, created_at)
        VALUES (gen_random_uuid(), other_chat_id, 1, 'USER', 'Another trip', at_time);

    BEGIN
        INSERT INTO messages (id, conversation_id, sequence, role, text, created_at)
            VALUES (gen_random_uuid(), chat_id, 1, 'ASSISTANT', 'duplicate', at_time);
        RAISE EXCEPTION 'Duplicate message sequence was accepted';
    EXCEPTION WHEN unique_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        IF violated <> 'messages_conversation_sequence_uq' THEN RAISE; END IF;
    END;

    INSERT INTO search_jobs (id, conversation_id, origin_city_id, destination_city_id,
                             outbound_date, return_date, adults, budget_amount, budget_currency,
                             criteria, status, warnings, created_at, finished_at)
        VALUES (job_id, chat_id, 'RU:MOS', 'TR:IST', '2027-06-10', '2027-06-17', 2, 1200, 'USD',
                criteria_doc, 'COMPLETED', '[]', at_time, at_time);
    INSERT INTO search_options (id, search_id, position, title, price_snapshot, total_amount, currency, sources, checked_at)
        VALUES (offer_id, job_id, 1, 'Minimum cost', price_doc, 950, 'USD', '[]', at_time);
    INSERT INTO walks (id, option_id, stops, distance_meters, walking_seconds, weather, warnings)
        VALUES (gen_random_uuid(), offer_id, '[]', 1200, 900, '[]', '[]');

    INSERT INTO saved_trips (id, user_id, conversation_id, source_search_id, source_option_id,
                             criteria_snapshot, option_snapshot, walk_snapshot, outbound_date, return_date,
                             total_amount, currency, checked_at, saved_at)
        VALUES (trip_id, owner_id, chat_id, job_id, offer_id, criteria_doc, option_doc, walk_doc,
                '2027-06-10', '2027-06-17', 950, 'USD', at_time, at_time);

    BEGIN
        INSERT INTO saved_trips SELECT gen_random_uuid(), user_id, conversation_id, source_search_id,
            source_option_id, criteria_snapshot, option_snapshot, walk_snapshot, outbound_date,
            return_date, total_amount, currency, checked_at, saved_at FROM saved_trips WHERE id = trip_id;
        RAISE EXCEPTION 'Duplicate bookmark was accepted';
    EXCEPTION WHEN unique_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        IF violated <> 'saved_trips_user_source_option_uq' THEN RAISE; END IF;
    END;

    BEGIN
        INSERT INTO saved_trips SELECT gen_random_uuid(), other_id, conversation_id, source_search_id,
            source_option_id, criteria_snapshot, option_snapshot, walk_snapshot, outbound_date,
            return_date, total_amount, currency, checked_at, saved_at FROM saved_trips WHERE id = trip_id;
        RAISE EXCEPTION 'Bookmark of another owner''s conversation was accepted';
    EXCEPTION WHEN foreign_key_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        IF violated <> 'saved_trips_owner_conversation_fk' THEN RAISE; END IF;
    END;

    UPDATE search_options SET total_amount = 1234, price_snapshot = '{"status":"PARTIAL"}' WHERE id = offer_id;
    DELETE FROM search_jobs WHERE id = job_id;

    IF EXISTS (SELECT 1 FROM search_options WHERE id = offer_id)
        OR EXISTS (SELECT 1 FROM walks WHERE option_id = offer_id) THEN
        RAISE EXCEPTION 'Temporary options or walks survived cleanup';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM saved_trips
                   WHERE id = trip_id AND user_id = owner_id AND conversation_id = chat_id
                     AND source_search_id = job_id AND source_option_id = offer_id
                     AND criteria_snapshot = criteria_doc AND option_snapshot = option_doc
                     AND walk_snapshot = walk_doc AND total_amount = 950 AND currency = 'USD'
                     AND checked_at = at_time) THEN
        RAISE EXCEPTION 'Saved snapshot was lost or changed after cleanup';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM messages
                   WHERE conversation_id = chat_id AND context_snapshot = option_doc AND search_id = job_id) THEN
        RAISE EXCEPTION 'History snapshot was lost during temporary search cleanup';
    END IF;
END $$;

ROLLBACK;
