# Scheduling Hot Queries — Year-1 PostgreSQL 16 `EXPLAIN (ANALYZE, BUFFERS)` Report

- **Task:** `SCH-31` (Issue `#131`)
- **User Story / NFR:** `US-014`, `NFR-P1` (`TC-NFR-P1`)
- **Design reference:** [02 — DB design: scheduling](../03-architecture/detailed-design/02-db-scheduling.md) §4 & §5
- **Migrations:**
  - Baseline: [`V001__schedule_template_slot.sql`](../../services/scheduling/src/main/resources/db/migration/V001__schedule_template_slot.sql), [`V002__appointment_history.sql`](../../services/scheduling/src/main/resources/db/migration/V002__appointment_history.sql)
  - Tuned: [`V003__slot_search_indexes.sql`](../../services/scheduling/src/main/resources/db/migration/V003__slot_search_indexes.sql)
- **Automated CI regression test:** [`SchedulingHotQueriesExplainTest.java`](../../services/scheduling/src/test/java/org/shp/scheduling/infra/SchedulingHotQueriesExplainTest.java)

---

## 1. Environment & Year-1 Synthetic Dataset

**Not reproduced:** The historical measurements and dataset statistics below were reported for an earlier run, but its seed, exact query parameters and cache state were not retained. They are not evidence that the replay below produces the same results. The replay fixture is a new deterministic, synthetic year-one-scale workload; its status and patient distributions differ from the historical dataset.

### Reproduce with the synthetic fixture

From the repository root, with Docker available, create a disposable database and apply the scheduling migrations directly (the messaging schema is not used by these queries). The container uses trust authentication and must not be exposed on a host port. The seed creates 120 schedules, 1,202,400 slots over 334 days, and 330,000 appointments across up to 20,000 synthetic patient IDs. UUIDs are deterministic MD5-derived identifiers; no real data is used. The seed must run only once on an empty database.

```bash
docker run -d --name sch31-benchmark --shm-size=512m -e POSTGRES_HOST_AUTH_METHOD=trust postgres:16-alpine
until docker exec sch31-benchmark pg_isready -U postgres; do sleep 1; done
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < services/scheduling/src/main/resources/db/migration/V001__schedule_template_slot.sql
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < services/scheduling/src/main/resources/db/migration/V002__appointment_history.sql
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < docs/06-testing/scheduling-query-seed.sql
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < docs/06-testing/scheduling-query-replay.sql
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < docs/06-testing/scheduling-query-replay.sql
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < services/scheduling/src/main/resources/db/migration/V003__slot_search_indexes.sql
docker exec sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres -c 'VACUUM ANALYZE scheduling.slot'
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < docs/06-testing/scheduling-query-replay.sql
docker exec -i sch31-benchmark psql -v ON_ERROR_STOP=1 -U postgres -d postgres < docs/06-testing/scheduling-query-replay.sql
docker rm -f sch31-benchmark
```

The replay file supplies every query and parameter, including the cursor and status predicates. `VACUUM ANALYZE` refreshes statistics. Run the replay once as a warm-up and again to record warm-cache results for each migration state. PostgreSQL shared buffers and the host OS cache are not cleared by this procedure; a cold-cache comparison requires a separately controlled host and must report how both caches were cleared. Record image digest, hardware, PostgreSQL settings, row counts, complete plans and repeated timings with any new results. Do not compare those results directly with the historical figures below.

On 2026-12-06, one replay per migration state completed on the new fixture. The specialty slot search used `ix_slot_free_by_specialty` both before and after V003. Cache conditions were uncontrolled, so these runs are a functional check of the procedure and index choice, not a timing benchmark.

### Row counts & table sizes

| Table | Rows | Heap Size | Indexes Size (Baseline `V001`+`V002`) |
|---|---|---|---|
| `scheduling.schedule` | `120` (10 doctors × 12 specialties) | — | `32 kB` (`schedule_pkey` 16 kB + `ux_schedule_active_practitioner_specialty` 16 kB) |
| `scheduling.slot` | `1,202,400` (`907,920` `busy`, `174,240` `free`, `120,240` `busy-unavailable`) | `317 MB` | `217 MB` |
| `scheduling.appointment` | `330,000` (`270,465` `fulfilled`, `31,795` `noshow`, `15,897` `cancelled`, `11,843` `booked` across `20,000` patients) | `92 MB` | `58 MB` |

### Index sizes (`slot` and `appointment`)

| Table | Index | Baseline (`V001`+`V002`) | After `V003` |
|---|---|---|---|
| `slot` | `ex_slot_no_overlap` | `116 MB` | `116 MB` |
| `slot` | `ix_slot_by_practitioner` | `53 MB` | `53 MB` |
| `slot` | `slot_pkey` | `46 MB` | `46 MB` |
| `slot` | `ix_slot_free_by_specialty` | `2,440 kB` | `2,440 kB` |
| `slot` | `ix_slot_by_schedule_start` (**added in `V003`**) | — | `68 MB` |
| `slot` | `ix_slot_free_by_practitioner` (**added in `V003`**) | — | `10,040 kB` |
| `appointment` | `ix_appointment_patient_start` | `18 MB` | `18 MB` |
| `appointment` | `ix_appointment_practitioner_start` | `17 MB` | `17 MB` |
| `appointment` | `appointment_pkey` | `13 MB` | `13 MB` |
| `appointment` | `ux_appointment_one_active_per_slot` | `11 MB` | `11 MB` |
| `appointment` | `ix_appointment_booked_end` | `152 kB` | `152 kB` |

---

## 2. Summary Comparison (Before vs After `V003`)

| Query | Description | Baseline Plan (`V001`+`V002`) | Baseline Buffers / Exec Time | Tuned Plan (`V003`) | Tuned Buffers / Exec Time | Outcome |
|---|---|---|---|---|---|---|
| **Q1a** | Free slots by specialty + 7d (`SlotSearchRepository`, NFR-P1) | `Index Scan using ix_slot_free_by_specialty` + `Incremental Sort` | 12 buffers / `0.109 ms` | `Index Scan using ix_slot_free_by_specialty` + `Incremental Sort` | 12 buffers / `0.074 ms` | Optimal (kept untouched) |
| **Q1b** | Free slots by specialty + practitioner + 7d (`SlotSearchRepository`) | `Bitmap Index Scan on ix_slot_by_practitioner` (84 rows filtered) | 214 buffers / `1.304 ms` | `Bitmap Index Scan on ix_slot_free_by_practitioner` (0 status rows filtered) | 130 buffers / `0.248 ms` | **5.3× faster**, partial index skips busy/blocked slots |
| **Q1c** | Free slots by practitioner only + 7d (`SlotSearchRepository`) | `Index Scan using ix_slot_by_practitioner` + `Incremental Sort` (15 rows filtered) | 40 buffers / `0.080 ms` | `Index Scan using ix_slot_free_by_practitioner` (no Sort, 0 filtered) | 24 buffers / `0.039 ms` | **2.1× faster**, matches ADR-0014 |
| **Q1d** | Free slots by specialty + keyset cursor `(start_at, id)` | `Index Scan using ix_slot_free_by_specialty` + `Incremental Sort` | 12 buffers / `0.089 ms` | *(same index `ix_slot_free_by_specialty`)* | — | Optimal |
| **Q2** | Patient appointments ordered newest first (`AppointmentSearchRepository`) | `Bitmap Index Scan on ix_appointment_patient_start` + `Sort` | 20 buffers / `0.245 ms` | *(unchanged)* | — | Optimal |
| **Q3** | Doctor appointments by day (`AppointmentSearchRepository`) | `Bitmap Index Scan on ix_appointment_practitioner_start` + `Sort` | 8 buffers / `0.121 ms` | *(unchanged)* | — | Optimal |
| **Q4a** | Slots of a `Schedule` by `tstzrange(start_at, end_at) &&` (`02 §4`) | `Bitmap Index Scan on ex_slot_no_overlap` | 217 buffers / `0.384 ms` | `Bitmap Index Scan on ex_slot_no_overlap` | 220 buffers / `0.439 ms` | Optimal |
| **Q4b** | Slots of a `Schedule` via `SlotSearchRepository` (`schedule_id` + `start_at` range) | `Bitmap Index Scan on ex_slot_no_overlap` scanning all 10,020 schedule rows (9,810 filtered) | **10,179 buffers** / **`54.080 ms`** | `Index Scan using ix_slot_by_schedule_start` (no Sort, 0 filtered) | **23 buffers** / **`0.061 ms`** | **886× faster**, **442× fewer buffers** |

---

## 3. Tuning Decisions (`V003__slot_search_indexes.sql`)

1. **Added `ix_slot_by_schedule_start ON scheduling.slot (schedule_id, start_at, id)` (`68 MB`):**
   - `SlotSearchRepository` filters `WHERE schedule_id = ? AND start_at >= ? AND start_at < ? ORDER BY start_at ASC, id ASC LIMIT 20` (and `SlotRepository.findByScheduleId` orders by `start_at, id`).
   - Because `ex_slot_no_overlap` is a GiST index on `(schedule_id, tstzrange(start_at, end_at))`, it cannot satisfy B-tree range predicates on `start_at` or `ORDER BY start_at, id`. PostgreSQL scanned every slot in the schedule (`10,020` rows across `10,020` heap blocks = `10,179` buffers), discarded `9,810` rows in a filter, and ran a Top-N heapsort (`54.080 ms`).
   - With `ix_slot_by_schedule_start`, PostgreSQL performs a forward `Index Scan` stopping at `LIMIT 20` with zero sort and `23` buffers (`0.061 ms`).
2. **Added `ix_slot_free_by_practitioner ON scheduling.slot (practitioner_id, start_at, id) WHERE status = 'free'` (`10,040 kB`):**
   - Satisfies free-slot searches filtered by `practitioner_id` without scanning busy or `busy-unavailable` rows (`ix_slot_by_practitioner` is `53 MB`) and eliminates the sort step for Q1c.
3. **Kept `ix_slot_free_by_specialty`, `ix_appointment_patient_start`, `ix_appointment_practitioner_start`, and `ex_slot_no_overlap` unchanged:**
   - All four already produced sub-millisecond index plans (`0.089 ms` – `0.384 ms`), and `SlotSearchRepositoryTest.freeSearchUsesThePartialIndex` explicitly asserts on `ix_slot_free_by_specialty`.

---

## 4. Verbatim `EXPLAIN (ANALYZE, BUFFERS)` Outputs

### 4.1 Baseline (`V001` + `V002`)

#### Q1a: Find free slots by specialty + 7-day range (`SlotSearchRepository`)
```text
 Limit  (cost=4.51..85.65 rows=20 width=127) (actual time=0.084..0.086 rows=20 loops=1)
   Buffers: shared read=12 written=4
   ->  Incremental Sort  (cost=4.51..1160.72 rows=285 width=127) (actual time=0.083..0.084 rows=20 loops=1)
         Sort Key: start_at, id
         Presorted Key: start_at
         Full-sort Groups: 1  Sort Method: quicksort  Average Memory: 30kB  Peak Memory: 30kB
         Buffers: shared read=12 written=4
         ->  Index Scan using ix_slot_free_by_specialty on slot  (cost=0.42..1148.04 rows=285 width=127) (actual time=0.023..0.074 rows=21 loops=1)
               Index Cond: ((specialty = 'cardiology'::text) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
               Buffers: shared read=12 written=4
 Planning:
   Buffers: shared hit=46 read=2 written=2
 Planning Time: 0.222 ms
 Execution Time: 0.109 ms
```

#### Q1b: Find free slots by specialty + practitioner + 7-day range
```text
 Limit  (cost=769.58..769.58 rows=2 width=127) (actual time=1.267..1.270 rows=20 loops=1)
   Buffers: shared hit=56 read=158 written=142
   ->  Sort  (cost=769.58..769.58 rows=2 width=127) (actual time=1.267..1.268 rows=20 loops=1)
         Sort Key: start_at, id
         Sort Method: top-N heapsort  Memory: 33kB
         Buffers: shared hit=56 read=158 written=142
         ->  Bitmap Heap Scan on slot  (cost=10.92..769.57 rows=2 width=127) (actual time=0.092..1.233 rows=126 loops=1)
               Recheck Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
               Filter: ((status = 'free'::text) AND (specialty = 'cardiology'::text))
               Rows Removed by Filter: 84
               Heap Blocks: exact=210
               Buffers: shared hit=56 read=158 written=142
               ->  Bitmap Index Scan on ix_slot_by_practitioner  (cost=0.00..10.92 rows=199 width=0) (actual time=0.039..0.039 rows=210 loops=1)
                     Index Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
                     Buffers: shared read=4 written=2
 Planning:
   Buffers: shared hit=3
 Planning Time: 0.076 ms
 Execution Time: 1.304 ms
```

#### Q1c: Find free slots by practitioner only + 7-day range
```text
 Limit  (cost=28.34..567.95 rows=20 width=127) (actual time=0.055..0.057 rows=20 loops=1)
   Buffers: shared hit=40
   ->  Incremental Sort  (cost=28.34..810.78 rows=29 width=127) (actual time=0.055..0.056 rows=20 loops=1)
         Sort Key: start_at, id
         Presorted Key: start_at
         Full-sort Groups: 1  Sort Method: quicksort  Average Memory: 30kB  Peak Memory: 30kB
         Buffers: shared hit=40
         ->  Index Scan using ix_slot_by_practitioner on slot  (cost=0.43..809.47 rows=29 width=127) (actual time=0.016..0.049 rows=21 loops=1)
               Index Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
               Filter: (status = 'free'::text)
               Rows Removed by Filter: 15
               Buffers: shared hit=40
 Planning Time: 0.052 ms
 Execution Time: 0.080 ms
```

#### Q1d: Find free slots by specialty + keyset cursor
```text
 Limit  (cost=46.05..922.78 rows=20 width=127) (actual time=0.045..0.047 rows=20 loops=1)
   Buffers: shared hit=12
   ->  Incremental Sort  (cost=46.05..1141.97 rows=25 width=127) (actual time=0.045..0.046 rows=20 loops=1)
         Sort Key: start_at, id
         Presorted Key: start_at
         Full-sort Groups: 1  Sort Method: quicksort  Average Memory: 30kB  Peak Memory: 30kB
         Buffers: shared hit=12
         ->  Index Scan using ix_slot_free_by_specialty on slot  (cost=0.42..1140.84 rows=25 width=127) (actual time=0.017..0.035 rows=21 loops=1)
               Index Cond: ((specialty = 'cardiology'::text) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone) AND (start_at >= '2026-12-01 01:30:00+00'::timestamp with time zone))
               Filter: (ROW(start_at, id) > ROW('2026-12-01 01:30:00+00'::timestamp with time zone, '00000000-0000-0000-0000-000000000000'::uuid))
               Buffers: shared hit=12
 Planning:
   Buffers: shared hit=3
 Planning Time: 0.083 ms
 Execution Time: 0.089 ms
```

#### Q2: Patient appointments (`AppointmentSearchRepository`)
```text
 Limit  (cost=67.38..67.42 rows=16 width=146) (actual time=0.207..0.210 rows=17 loops=1)
   Buffers: shared hit=5 read=15 written=15
   ->  Sort  (cost=67.38..67.42 rows=16 width=146) (actual time=0.207..0.208 rows=17 loops=1)
         Sort Key: start_at DESC, id
         Sort Method: quicksort  Memory: 29kB
         Buffers: shared hit=5 read=15 written=15
         ->  Bitmap Heap Scan on appointment  (cost=4.55..67.06 rows=16 width=146) (actual time=0.065..0.198 rows=17 loops=1)
               Recheck Cond: (patient_id = '0c53ce5d-80cd-b365-a73e-57194abcaf9b'::uuid)
               Heap Blocks: exact=17
               Buffers: shared hit=5 read=15 written=15
               ->  Bitmap Index Scan on ix_appointment_patient_start  (cost=0.00..4.54 rows=16 width=0) (actual time=0.047..0.048 rows=17 loops=1)
                     Index Cond: (patient_id = '0c53ce5d-80cd-b365-a73e-57194abcaf9b'::uuid)
                     Buffers: shared read=3 written=3
 Planning:
   Buffers: shared hit=24
 Planning Time: 0.213 ms
 Execution Time: 0.245 ms
```

#### Q3: Doctor appointments by day (`AppointmentSearchRepository`)
```text
 Limit  (cost=24.35..24.36 rows=5 width=146) (actual time=0.076..0.077 rows=5 loops=1)
   Buffers: shared hit=3 read=5 written=5
   ->  Sort  (cost=24.35..24.36 rows=5 width=146) (actual time=0.076..0.076 rows=5 loops=1)
         Sort Key: start_at, id
         Sort Method: quicksort  Memory: 26kB
         Buffers: shared hit=3 read=5 written=5
         ->  Bitmap Heap Scan on appointment  (cost=4.49..24.29 rows=5 width=146) (actual time=0.056..0.072 rows=5 loops=1)
               Recheck Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-03 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-04 00:00:00+00'::timestamp with time zone))
               Heap Blocks: exact=5
               Buffers: shared hit=3 read=5 written=5
               ->  Bitmap Index Scan on ix_appointment_practitioner_start  (cost=0.00..4.49 rows=5 width=0) (actual time=0.043..0.043 rows=5 loops=1)
                     Index Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-03 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-04 00:00:00+00'::timestamp with time zone))
                     Buffers: shared read=3 written=3
 Planning Time: 0.066 ms
 Execution Time: 0.121 ms
```

#### Q4a: Slots of a Schedule by `tstzrange` overlap (`02 §4`)
```text
 Bitmap Heap Scan on slot  (cost=14.47..780.53 rows=201 width=127) (actual time=0.128..0.358 rows=210 loops=1)
   Recheck Cond: ((schedule_id = '068ee3a8-9ed9-88c8-ec5f-8f979a264022'::uuid) AND (tstzrange(start_at, end_at) && '["2026-12-01 00:00:00+00","2026-12-08 00:00:00+00")'::tstzrange))
   Heap Blocks: exact=210
   Buffers: shared hit=210 read=7 written=7
   ->  Bitmap Index Scan on ex_slot_no_overlap  (cost=0.00..14.42 rows=201 width=0) (actual time=0.110..0.110 rows=210 loops=1)
         Index Cond: ((schedule_id = '068ee3a8-9ed9-88c8-ec5f-8f979a264022'::uuid) AND (tstzrange(start_at, end_at) && '["2026-12-01 00:00:00+00","2026-12-08 00:00:00+00")'::tstzrange))
         Buffers: shared read=7 written=7
 Planning:
   Buffers: shared hit=5
 Planning Time: 0.067 ms
 Execution Time: 0.384 ms
```

#### Q4b: Slots of a Schedule via `SlotSearchRepository` (`schedule_id` + `start_at` range)
```text
 Limit  (cost=23868.91..23868.96 rows=20 width=127) (actual time=53.937..53.941 rows=20 loops=1)
   Buffers: shared hit=4877 read=5302 written=4882
   ->  Sort  (cost=23868.91..23869.32 rows=162 width=127) (actual time=53.936..53.938 rows=20 loops=1)
         Sort Key: start_at, id
         Sort Method: top-N heapsort  Memory: 33kB
         Buffers: shared hit=4877 read=5302 written=4882
         ->  Bitmap Heap Scan on slot  (cost=571.39..23864.60 rows=162 width=127) (actual time=4.218..53.828 rows=210 loops=1)
               Recheck Cond: (schedule_id = '068ee3a8-9ed9-88c8-ec5f-8f979a264022'::uuid)
               Filter: ((start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone) AND (status = ANY ('{free,busy,busy-unavailable}'::text[])))
               Rows Removed by Filter: 9810
               Heap Blocks: exact=10020
               Buffers: shared hit=4877 read=5302 written=4882
               ->  Bitmap Index Scan on ex_slot_no_overlap  (cost=0.00..571.35 rows=9992 width=0) (actual time=2.341..2.342 rows=10020 loops=1)
                     Index Cond: (schedule_id = '068ee3a8-9ed9-88c8-ec5f-8f979a264022'::uuid)
                     Buffers: shared hit=7 read=152 written=150
 Planning Time: 0.058 ms
 Execution Time: 54.080 ms
```

---

### 4.2 Tuned (`V001` + `V002` + `V003`)

#### Q1a: Find free slots by specialty + 7-day range
```text
 Limit  (cost=4.50..85.41 rows=20 width=127) (actual time=0.049..0.051 rows=20 loops=1)
   Buffers: shared hit=9 read=3
   ->  Incremental Sort  (cost=4.50..1165.59 rows=287 width=127) (actual time=0.049..0.049 rows=20 loops=1)
         Sort Key: start_at, id
         Presorted Key: start_at
         Full-sort Groups: 1  Sort Method: quicksort  Average Memory: 30kB  Peak Memory: 30kB
         Buffers: shared hit=9 read=3
         ->  Index Scan using ix_slot_free_by_specialty on slot  (cost=0.42..1152.82 rows=287 width=127) (actual time=0.022..0.038 rows=21 loops=1)
               Index Cond: ((specialty = 'cardiology'::text) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
               Buffers: shared hit=9 read=3
 Planning:
   Buffers: shared hit=64 read=2
 Planning Time: 0.292 ms
 Execution Time: 0.074 ms
```

#### Q1b: Find free slots by specialty + practitioner + 7-day range
```text
 Limit  (cost=115.10..115.10 rows=2 width=127) (actual time=0.207..0.209 rows=20 loops=1)
   Buffers: shared hit=126 read=4
   ->  Sort  (cost=115.10..115.10 rows=2 width=127) (actual time=0.207..0.208 rows=20 loops=1)
         Sort Key: start_at, id
         Sort Method: top-N heapsort  Memory: 33kB
         Buffers: shared hit=126 read=4
         ->  Bitmap Heap Scan on slot  (cost=4.77..115.09 rows=2 width=127) (actual time=0.036..0.181 rows=126 loops=1)
               Recheck Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone) AND (status = 'free'::text))
               Filter: (specialty = 'cardiology'::text)
               Heap Blocks: exact=126
               Buffers: shared hit=126 read=4
               ->  Bitmap Index Scan on ix_slot_free_by_practitioner  (cost=0.00..4.77 rows=28 width=0) (actual time=0.025..0.025 rows=126 loops=1)
                     Index Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
                     Buffers: shared read=4
 Planning:
   Buffers: shared hit=3
 Planning Time: 0.088 ms
 Execution Time: 0.248 ms
```

#### Q1c: Find free slots by practitioner only + 7-day range
```text
 Limit  (cost=0.42..83.82 rows=20 width=127) (actual time=0.014..0.026 rows=20 loops=1)
   Buffers: shared hit=24
   ->  Index Scan using ix_slot_free_by_practitioner on slot  (cost=0.42..117.18 rows=28 width=127) (actual time=0.013..0.024 rows=20 loops=1)
         Index Cond: ((practitioner_id = '5c29c2a1-08ae-3a48-21c5-14bf4b17cc41'::uuid) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
         Buffers: shared hit=24
 Planning Time: 0.062 ms
 Execution Time: 0.039 ms
```

#### Q4a: Slots of a Schedule by `tstzrange` overlap (`02 §4`)
```text
 Bitmap Heap Scan on slot  (cost=14.46..774.58 rows=200 width=127) (actual time=0.144..0.408 rows=210 loops=1)
   Recheck Cond: ((schedule_id = '068ee3a8-9ed9-88c8-ec5f-8f979a264022'::uuid) AND (tstzrange(start_at, end_at) && '["2026-12-01 00:00:00+00","2026-12-08 00:00:00+00")'::tstzrange))
   Heap Blocks: exact=210
   Buffers: shared hit=189 read=31 written=4
   ->  Bitmap Index Scan on ex_slot_no_overlap  (cost=0.00..14.41 rows=200 width=0) (actual time=0.126..0.126 rows=210 loops=1)
         Index Cond: ((schedule_id = '068ee3a8-9ed9-88c8-ec5f-8f979a264022'::uuid) AND (tstzrange(start_at, end_at) && '["2026-12-01 00:00:00+00","2026-12-08 00:00:00+00")'::tstzrange))
         Buffers: shared read=10
 Planning:
   Buffers: shared hit=3
 Planning Time: 0.081 ms
 Execution Time: 0.439 ms
```

#### Q4b: Slots of a Schedule via `SlotSearchRepository` (`schedule_id` + `start_at` range)
```text
 Limit  (cost=0.43..81.86 rows=20 width=127) (actual time=0.033..0.046 rows=20 loops=1)
   Buffers: shared hit=20 read=3 written=3
   ->  Index Scan using ix_slot_by_schedule_start on slot  (cost=0.43..806.61 rows=198 width=127) (actual time=0.032..0.044 rows=20 loops=1)
         Index Cond: ((schedule_id = '068ee3a8-9ed9-88c8-ec5f-8f979a264022'::uuid) AND (start_at >= '2026-12-01 00:00:00+00'::timestamp with time zone) AND (start_at < '2026-12-08 00:00:00+00'::timestamp with time zone))
         Filter: (status = ANY ('{free,busy,busy-unavailable}'::text[]))
         Buffers: shared hit=20 read=3 written=3
 Planning:
   Buffers: shared hit=3
 Planning Time: 0.073 ms
 Execution Time: 0.061 ms
```
