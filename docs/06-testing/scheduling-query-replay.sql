\set ON_ERROR_STOP on
-- Fixed synthetic parameters used by every query below.
SELECT md5('schedule-1') AS schedule_id, md5('practitioner-0') AS practitioner_id,
       md5('patient-1') AS patient_id \gset
\set from_ts '2026-12-01 00:00:00+00'
\set day_ts '2026-12-02 00:00:00+00'
\set week_ts '2026-12-08 00:00:00+00'
\set cursor_ts '2026-12-01 01:30:00+00'
\set cursor_id '00000000-0000-0000-0000-000000000000'
\echo Q1a specialty
EXPLAIN (ANALYZE, BUFFERS) SELECT id, version_id, last_updated, schedule_id, practitioner_id, specialty, status, start_at, end_at, content::text AS content FROM scheduling.slot WHERE status IN ('free') AND specialty = 'cardiology' AND start_at >= :'from_ts'::timestamptz AND start_at < :'week_ts'::timestamptz ORDER BY start_at, id LIMIT 20;
\echo Q1b specialty and practitioner
EXPLAIN (ANALYZE, BUFFERS) SELECT id, version_id, last_updated, schedule_id, practitioner_id, specialty, status, start_at, end_at, content::text AS content FROM scheduling.slot WHERE status IN ('free') AND specialty = 'cardiology' AND practitioner_id = :'practitioner_id'::uuid AND start_at >= :'from_ts'::timestamptz AND start_at < :'week_ts'::timestamptz ORDER BY start_at, id LIMIT 20;
\echo Q1c practitioner
EXPLAIN (ANALYZE, BUFFERS) SELECT id, version_id, last_updated, schedule_id, practitioner_id, specialty, status, start_at, end_at, content::text AS content FROM scheduling.slot WHERE status IN ('free') AND practitioner_id = :'practitioner_id'::uuid AND start_at >= :'from_ts'::timestamptz AND start_at < :'week_ts'::timestamptz ORDER BY start_at, id LIMIT 20;
\echo Q1d cursor
EXPLAIN (ANALYZE, BUFFERS) SELECT id, version_id, last_updated, schedule_id, practitioner_id, specialty, status, start_at, end_at, content::text AS content FROM scheduling.slot WHERE status IN ('free') AND specialty = 'cardiology' AND start_at >= :'from_ts'::timestamptz AND start_at < :'week_ts'::timestamptz AND (start_at, id) > (:'cursor_ts'::timestamptz, :'cursor_id'::uuid) ORDER BY start_at, id LIMIT 20;
\echo Q2 patient
EXPLAIN (ANALYZE, BUFFERS) SELECT id, version_id, last_updated, status, slot_id, patient_id, practitioner_id, specialty, start_at, end_at, content::text AS content FROM scheduling.appointment WHERE patient_id = :'patient_id'::uuid ORDER BY start_at DESC, id ASC LIMIT 20;
\echo Q3 practitioner day
EXPLAIN (ANALYZE, BUFFERS) SELECT id, version_id, last_updated, status, slot_id, patient_id, practitioner_id, specialty, start_at, end_at, content::text AS content FROM scheduling.appointment WHERE practitioner_id = :'practitioner_id'::uuid AND start_at >= :'from_ts'::timestamptz AND start_at < :'day_ts'::timestamptz ORDER BY start_at ASC, id ASC LIMIT 20;
\echo Q4a overlap
EXPLAIN (ANALYZE, BUFFERS) SELECT id, start_at FROM scheduling.slot WHERE schedule_id = :'schedule_id'::uuid AND tstzrange(start_at, end_at) && tstzrange(:'from_ts'::timestamptz, :'day_ts'::timestamptz) ORDER BY start_at, id;
\echo Q4b schedule
EXPLAIN (ANALYZE, BUFFERS) SELECT id, version_id, last_updated, schedule_id, practitioner_id, specialty, status, start_at, end_at, content::text AS content FROM scheduling.slot WHERE status IN ('busy', 'busy-unavailable', 'free') AND schedule_id = :'schedule_id'::uuid AND start_at >= :'from_ts'::timestamptz AND start_at < :'week_ts'::timestamptz ORDER BY start_at, id LIMIT 20;
