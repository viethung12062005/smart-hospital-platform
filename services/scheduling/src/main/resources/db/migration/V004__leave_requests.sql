SET search_path = scheduling, public;

-- Doctor shift or multi-day leave requests subject to nurse/admin approval (S19-S22).
CREATE TABLE leave_request (
    id                   uuid        PRIMARY KEY,
    version_id           integer     NOT NULL DEFAULT 1 CHECK (version_id > 0),
    schedule_id          uuid        NOT NULL REFERENCES schedule (id),
    practitioner_id      uuid        NOT NULL,
    practitioner_display text,
    specialty            text        NOT NULL,
    from_date            date        NOT NULL,
    to_date              date        NOT NULL,
    shift                text        NOT NULL CHECK (shift IN ('all', 'morning', 'afternoon')),
    reason               text        NOT NULL,
    status               text        NOT NULL CHECK (status IN ('pending', 'approved', 'rejected', 'cancelled')),
    requested_by         text        NOT NULL,
    created_at           timestamptz NOT NULL,
    reviewed_by          text,
    reviewed_by_role     text,
    reviewed_at          timestamptz,
    review_note          text,
    blocked_slots_count  integer     NOT NULL DEFAULT 0 CHECK (blocked_slots_count >= 0),
    CONSTRAINT ck_leave_request_dates CHECK (to_date >= from_date)
);

CREATE INDEX ix_leave_request_practitioner ON leave_request (practitioner_id, created_at DESC);
CREATE INDEX ix_leave_request_status       ON leave_request (status, created_at DESC);
