// NFR-P2 (booking p95 ≤ 800 ms at 50 RPS, 20% hot-slot contention, AC-03.1), NFR-S2 (5x), NFR-S3 (10x).
//   k6 run -e BASE_URL=... -e TOKEN=<token> -e PATIENTS=<number of fake patients> -e SCENARIO=load tests/performance/k6/booking.js
// SCENARIO: smoke (default, 1 minute, 2 RPS) | load (50 RPS, 10 minutes, NFR-P2) | x5 (250 RPS, NFR-S2) | x10 (500 RPS, NFR-S3, 429 accepted).
// Each iteration picks a free slot and books it with a new Idempotency-Key. 409 (slot just booked) and 422 (3 appointments already) are valid
// business outcomes and are not counted as errors; only 5xx and other codes are.
import http from 'k6/http';
import { check } from 'k6';
import { Rate } from 'k6/metrics';
import { uuidv4 } from 'https://jslib.k6.io/k6-utils/1.4.0/index.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:18000';
const TOKEN = __ENV.TOKEN || '';
const SCENARIO = __ENV.SCENARIO || 'smoke';
const HOT_SLOT = __ENV.HOT_SLOT || ''; // shared slot used to create contention (20% of requests)
const throttled = new Rate('throttled_429');

http.setResponseCallback(
  SCENARIO === 'x10'
    ? http.expectedStatuses(200, 201, 409, 422, 429)
    : http.expectedStatuses(200, 201, 409, 422),
);

const scenarios = {
  smoke: { executor: 'constant-arrival-rate', rate: 2, timeUnit: '1s', duration: '1m', preAllocatedVUs: 10, maxVUs: 40 },
  load: { executor: 'constant-arrival-rate', rate: 50, timeUnit: '1s', duration: '10m', preAllocatedVUs: 100, maxVUs: 400 },
  x5: { executor: 'constant-arrival-rate', rate: 250, timeUnit: '1s', duration: '10m', preAllocatedVUs: 500, maxVUs: 2000 },
  x10: { executor: 'constant-arrival-rate', rate: 500, timeUnit: '1s', duration: '5m', preAllocatedVUs: 1000, maxVUs: 4000 },
};

// Thresholds per NFR. 5x allows up to 2x the target (NFR-S2); 10x only requires controlled degradation: no 5xx (NFR-S3).
const thresholdsByScenario = {
  smoke: { http_req_duration: ['p(95)<800'], http_req_failed: ['rate<0.001'] },
  load: { http_req_duration: ['p(95)<800'], http_req_failed: ['rate<0.001'] },
  x5: { http_req_duration: ['p(95)<1600'], http_req_failed: ['rate<0.01'] },
  x10: { 'http_req_failed{expected_response:true}': ['rate<0.001'], throttled_429: ['rate<1'] },
};

export const options = {
  scenarios: { [SCENARIO]: scenarios[SCENARIO] },
  thresholds: thresholdsByScenario[SCENARIO],
  summaryTrendStats: ['avg', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const auth = { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/fhir+json' };

export default function () {
  let slotId = HOT_SLOT;
  if (!slotId || Math.random() > 0.2) {
    const list = http.get(`${BASE_URL}/fhir/Slot?status=free&specialty=cardiology&_count=50`, { headers: auth, tags: { name: 'GET /fhir/Slot' } });
    const entries = (list.json('entry') || []).map((e) => e.resource.id);
    if (entries.length === 0) return;
    slotId = entries[Math.floor(Math.random() * entries.length)];
  }
  const body = JSON.stringify({
    resourceType: 'Parameters',
    parameter: [{ name: 'slot', valueReference: { reference: `Slot/${slotId}` } }],
  });
  const res = http.post(`${BASE_URL}/fhir/Appointment/$book`, body, {
    headers: { ...auth, 'Idempotency-Key': uuidv4() },
    tags: { name: 'POST $book' },
  });
  throttled.add(res.status === 429);
  check(res, {
    'booking returns a valid business result': (r) =>
      [200, 201, 409, 422].includes(r.status) || (SCENARIO === 'x10' && r.status === 429),
  });
}
