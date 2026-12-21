SET search_path = scheduling, public;

ALTER TABLE leave_request
    DROP CONSTRAINT IF EXISTS leave_request_shift_check,
    ADD CONSTRAINT leave_request_shift_check
        CHECK (shift IN ('all', 'morning', 'afternoon', 'evening'));
