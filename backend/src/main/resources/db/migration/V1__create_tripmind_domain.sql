CREATE TABLE users (
    id uuid PRIMARY KEY,
    email varchar(254) NOT NULL,
    password_hash varchar(255) NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT users_email_nonempty CHECK (email = btrim(email) AND email <> '')
);

CREATE UNIQUE INDEX users_email_ci_uq ON users (lower(email));

CREATE TABLE conversations (
    id uuid PRIMARY KEY,
    user_id uuid REFERENCES users (id),
    -- Отдельный маркер в HttpSession, не значение JSESSIONID.
    guest_session_id uuid,
    title varchar(255) NOT NULL,
    criteria_draft jsonb,
    -- Исторические идентификаторы: не зависят от срока жизни выдачи.
    selected_search_id uuid,
    selected_option_id uuid,
    created_at timestamptz NOT NULL,
    last_message_at timestamptz,
    CONSTRAINT conversations_owner_xor CHECK (num_nonnulls(user_id, guest_session_id) = 1),
    CONSTRAINT conversations_owner_ref UNIQUE (id, user_id),
    CONSTRAINT conversations_selected_pair CHECK (num_nonnulls(selected_search_id, selected_option_id) <> 1),
    CONSTRAINT conversations_draft_object CHECK (jsonb_typeof(criteria_draft) = 'object')
);

CREATE INDEX conversations_user_activity_idx
    ON conversations (user_id, (coalesce(last_message_at, created_at)) DESC, id DESC)
    WHERE user_id IS NOT NULL;

CREATE INDEX conversations_guest_idx ON conversations (guest_session_id) WHERE guest_session_id IS NOT NULL;

CREATE TABLE messages (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES conversations (id) ON DELETE CASCADE,
    sequence integer NOT NULL CHECK (sequence > 0),
    role varchar(16) NOT NULL CHECK (role IN ('USER', 'ASSISTANT')),
    text text NOT NULL CHECK (btrim(text) <> ''),
    created_at timestamptz NOT NULL,
    -- Снимок может включать варианты с checkedAt, выбор города и ответ агента.
    context_snapshot jsonb,
    search_id uuid,
    selected_option_id uuid,
    CONSTRAINT messages_conversation_sequence_uq UNIQUE (conversation_id, sequence),
    CONSTRAINT messages_snapshot_object CHECK (jsonb_typeof(context_snapshot) = 'object'),
    CONSTRAINT messages_selected_search CHECK (selected_option_id IS NULL OR search_id IS NOT NULL)
);

CREATE TABLE search_jobs (
    id uuid PRIMARY KEY,
    conversation_id uuid NOT NULL REFERENCES conversations (id) ON DELETE CASCADE,
    origin_city_id text NOT NULL,
    destination_city_id text NOT NULL,
    outbound_date date NOT NULL,
    return_date date NOT NULL,
    adults integer NOT NULL CHECK (adults > 0),
    budget_amount numeric(19, 2) NOT NULL CHECK (budget_amount > 0),
    budget_currency varchar(3) NOT NULL CHECK (budget_currency ~ '^[A-Z]{3}$'),
    criteria jsonb NOT NULL CHECK (jsonb_typeof(criteria) = 'object'),
    status varchar(16) NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'PARTIAL', 'FAILED')),
    warnings jsonb NOT NULL CHECK (jsonb_typeof(warnings) = 'array'),
    created_at timestamptz NOT NULL,
    finished_at timestamptz,
    CONSTRAINT search_jobs_ordered_dates CHECK (return_date > outbound_date)
);

CREATE INDEX search_jobs_conversation_created_idx ON search_jobs (conversation_id, created_at DESC, id DESC);
CREATE INDEX search_jobs_finished_idx ON search_jobs (finished_at) WHERE finished_at IS NOT NULL;

CREATE TABLE search_options (
    id uuid PRIMARY KEY,
    search_id uuid NOT NULL REFERENCES search_jobs (id) ON DELETE CASCADE,
    position integer NOT NULL CHECK (position BETWEEN 1 AND 3),
    title varchar(255) NOT NULL,
    outbound_segments jsonb CHECK (jsonb_typeof(outbound_segments) = 'array'),
    inbound_segments jsonb CHECK (jsonb_typeof(inbound_segments) = 'array'),
    stay jsonb CHECK (jsonb_typeof(stay) = 'object'),
    price_snapshot jsonb NOT NULL CHECK (jsonb_typeof(price_snapshot) = 'object'),
    total_amount numeric(19, 2) CHECK (total_amount >= 0),
    currency varchar(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    sources jsonb NOT NULL CHECK (jsonb_typeof(sources) = 'array'),
    reason text,
    checked_at timestamptz NOT NULL,
    CONSTRAINT search_options_search_position_uq UNIQUE (search_id, position)
);

CREATE TABLE walks (
    id uuid PRIMARY KEY,
    option_id uuid NOT NULL REFERENCES search_options (id) ON DELETE CASCADE,
    stops jsonb NOT NULL CHECK (jsonb_typeof(stops) = 'array'),
    distance_meters double precision CHECK (distance_meters >= 0 AND distance_meters < 'Infinity'::float8),
    walking_seconds double precision CHECK (walking_seconds >= 0 AND walking_seconds < 'Infinity'::float8),
    geometry jsonb CHECK (jsonb_typeof(geometry) = 'object'),
    weather jsonb NOT NULL CHECK (jsonb_typeof(weather) = 'array'),
    warnings jsonb NOT NULL CHECK (jsonb_typeof(warnings) = 'array'),
    CONSTRAINT walks_option_uq UNIQUE (option_id)
);

CREATE TABLE saved_trips (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users (id),
    conversation_id uuid NOT NULL,
    -- Это исторические ID, а не FK на временные search_jobs/search_options.
    source_search_id uuid NOT NULL,
    source_option_id uuid NOT NULL,
    criteria_snapshot jsonb NOT NULL CHECK (jsonb_typeof(criteria_snapshot) = 'object'),
    option_snapshot jsonb NOT NULL CHECK (jsonb_typeof(option_snapshot) = 'object'),
    walk_snapshot jsonb CHECK (jsonb_typeof(walk_snapshot) = 'object'),
    outbound_date date NOT NULL,
    return_date date NOT NULL,
    total_amount numeric(19, 2) CHECK (total_amount >= 0),
    currency varchar(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    checked_at timestamptz NOT NULL,
    saved_at timestamptz NOT NULL,
    CONSTRAINT saved_trips_owner_conversation_fk
        FOREIGN KEY (conversation_id, user_id) REFERENCES conversations (id, user_id),
    CONSTRAINT saved_trips_user_source_option_uq UNIQUE (user_id, source_option_id),
    CONSTRAINT saved_trips_ordered_dates CHECK (return_date > outbound_date)
);

CREATE INDEX saved_trips_user_saved_idx ON saved_trips (user_id, saved_at DESC, id DESC);
CREATE INDEX saved_trips_conversation_owner_idx ON saved_trips (conversation_id, user_id);
