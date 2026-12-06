\set ON_ERROR_STOP on
-- Deterministic, synthetic identifiers; run once on an empty migrated database.
INSERT INTO scheduling.schedule
    (id, version_id, last_updated, active, practitioner_id, specialty, horizon_start, horizon_end, content)
SELECT md5('schedule-' || n)::uuid, 1, '2026-12-01Z', true,
       md5('practitioner-' || ((n - 1) / 12))::uuid,
       (ARRAY['cardiology','dermatology','pediatrics','internal-medicine','neurology','ent',
              'orthopedics','ophthalmology','gastroenterology','endocrinology',
              'general-surgery','obstetrics-gynecology'])[1 + ((n - 1) % 12)],
       '2026-12-01', '2027-11-30', '{"resourceType":"Schedule"}'::jsonb
FROM generate_series(1, 120) n;

INSERT INTO scheduling.slot
    (id, version_id, last_updated, schedule_id, practitioner_id, specialty, status, start_at, end_at, content)
SELECT md5('slot-' || s.id || '-' || n)::uuid, 1, '2026-12-01Z', s.id,
       s.practitioner_id, s.specialty,
       CASE WHEN n % 10 = 0 THEN 'busy-unavailable' WHEN n % 7 < 2 THEN 'free' ELSE 'busy' END,
       '2026-12-01 00:00Z'::timestamptz + (n / 30) * interval '1 day' + (n % 30) * interval '15 minutes',
       '2026-12-01 00:00Z'::timestamptz + (n / 30) * interval '1 day' + (n % 30 + 1) * interval '15 minutes',
       '{"resourceType":"Slot"}'::jsonb
FROM scheduling.schedule s CROSS JOIN generate_series(0, 10019) n;

INSERT INTO scheduling.appointment
    (id, version_id, last_updated, status, slot_id, patient_id, practitioner_id, specialty,
     start_at, end_at, channel, booked_by, content)
SELECT md5('appointment-' || id)::uuid, 1, '2026-12-01Z',
       CASE WHEN rn % 25 = 0 THEN 'booked' ELSE 'fulfilled' END,
       id, md5('patient-' || (rn % 20000))::uuid, practitioner_id, specialty,
       start_at, end_at, 'web', 'synthetic-seed', '{"resourceType":"Appointment"}'::jsonb
FROM (SELECT id, practitioner_id, specialty, start_at, end_at,
             row_number() OVER (ORDER BY start_at, id) AS rn
      FROM scheduling.slot WHERE status = 'busy' ORDER BY start_at, id LIMIT 330000) slots;

VACUUM ANALYZE scheduling.schedule;
VACUUM ANALYZE scheduling.slot;
VACUUM ANALYZE scheduling.appointment;
