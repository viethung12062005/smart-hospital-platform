SET search_path = scheduling, public;

-- Accelerates S8 slot search filtered by schedule + start_at range (and SlotRepository.findByScheduleId)
-- without scanning every slot of the schedule through the GiST exclusion index (SCH-31).
CREATE INDEX ix_slot_by_schedule_start
    ON slot (schedule_id, start_at, id);

-- Partial index for free-slot search by practitioner (ADR-0014, SCH-31): avoids scanning busy/blocked slots
-- and satisfies ORDER BY start_at, id with no sort.
CREATE INDEX ix_slot_free_by_practitioner
    ON slot (practitioner_id, start_at, id) WHERE status = 'free';
