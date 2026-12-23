CREATE TABLE culture_event (
    source text NOT NULL CHECK (source IN ('seoul', 'kopis')),
    source_id text NOT NULL,
    title text NOT NULL,
    category text NOT NULL,
    district text,
    venue text NOT NULL,
    start_date date NOT NULL,
    end_date date NOT NULL CHECK (end_date >= start_date),
    schedule_text text NOT NULL,
    source_url text,
    listed boolean NOT NULL DEFAULT true,
    PRIMARY KEY (source, source_id)
);
CREATE TABLE event_link (
    source text NOT NULL,
    source_id text NOT NULL,
    url text NOT NULL,
    name text NOT NULL,
    lookup_key text,
    PRIMARY KEY (source, source_id, url),
    FOREIGN KEY (source, source_id) REFERENCES culture_event
);
CREATE INDEX event_link_lookup ON event_link (lookup_key);
CREATE TABLE source_snapshot (
    source text PRIMARY KEY CHECK (source IN ('seoul', 'kopis')),
    last_success_at timestamptz NOT NULL,
    coverage_from date,
    coverage_to date,
    stale boolean NOT NULL DEFAULT false,
    CHECK ((coverage_from IS NULL) = (coverage_to IS NULL)),
    CHECK (coverage_from <= coverage_to)
);
CREATE TABLE sync_commit_receipt (
    source text NOT NULL CHECK (source IN ('seoul', 'kopis')),
    attempt_id uuid NOT NULL,
    committed_at timestamptz NOT NULL,
    PRIMARY KEY (source, attempt_id)
);
