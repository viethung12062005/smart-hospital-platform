// NFR-P1 + NFR-P2 (combined find-and-book: slot search p95 ≤ 300 ms, booking p95 ≤ 800 ms at 50 RPS, 20% hot-slot contention), NFR-S2 (5x), NFR-S3 (10x).
// Run on production-sized UAT with 50,000 fake patients, after warm-up:
//   k6 run -e BASE_URL=https://api.uat.example.org -e TOKEN=<fake patient token> -e SCENARIO=load tests/performance/k6/find-and-book.js
// SCENARIO: smoke (default, 1 minute, 2 RPS) | load (50 RPS, 10 minutes, NFR-P1+P2) | x5 (250 RPS, NFR-S2) | x10 (500 RPS, NFR-S3, 429 accepted).
// Each iteration searches free slots for a random specialty, then books one (or HOT_SLOT 20% of the time) with a new Idempotency-Key.
// 409 (slot just booked) and 422 (3 appointments already) are valid business outcomes and are not counted as errors; only 5xx and other codes are.
import http from 'k6/http';
import { check } from 'k6';
import { Rate } from 'k6/metrics';
import { uuidv4 } from 'https://jslib.k6.io/k6-utils/1.4.0/index.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:18000';
const TOKEN = __ENV.TOKEN || '';
const SCENARIO = __ENV.SCENARIO || 'smoke';
const HOT_SLOT = __ENV.HOT_SLOT || ''; // shared slot used to create contention (20% of requests)
const specialties = ['cardiology', 'general-medicine', 'pediatrics', 'dermatology'];
const throttled = new Rate('throttled_429');

http.setResponseCallback(
  SCENARIO === 'x10'
    ? http.expectedStatuses(200, 201, 409, 422, 429)
    : http.expectedStatuses(200, 201, 409, 422),
);

// Arrival rate counts iterations (1 search + 1 booking); booking.js remains the pure NFR-P2 50-RPS booking reference.
const scenarios = {
  smoke: { executor: 'constant-arrival-rate', rate: 2, timeUnit: '1s', duration: '1m', preAllocatedVUs: 10, maxVUs: 40 },
  load: { executor: 'constant-arrival-rate', rate: 50, timeUnit: '1s', duration: '10m', preAllocatedVUs: 100, maxVUs: 400 },
  x5: { executor: 'constant-arrival-rate', rate: 250, timeUnit: '1s', duration: '10m', preAllocatedVUs: 500, maxVUs: 2000 },
  x10: { executor: 'constant-arrival-rate', rate: 500, timeUnit: '1s', duration: '5m', preAllocatedVUs: 1000, maxVUs: 4000 },
};

// Thresholds per NFR. 5x allows up to 2x the target (NFR-S2); 10x only requires controlled degradation: no 5xx (NFR-S3).
const thresholdsByScenario = {
  smoke: {
    'http_req_duration{name:GET /fhir/Slot}': ['p(95)<300'],
    'http_req_duration{name:POST $book}': ['p(95)<800'],
    http_req_failed: ['rate<0.001'],
  },
  load: {
    'http_req_duration{name:GET /fhir/Slot}': ['p(95)<300'],
    'http_req_duration{name:POST $book}': ['p(95)<800'],
    http_req_failed: ['rate<0.001'],
  },
  x5: {
    'http_req_duration{name:GET /fhir/Slot}': ['p(95)<600'],
    'http_req_duration{name:POST $book}': ['p(95)<1600'],
    http_req_failed: ['rate<0.01'],
  },
  x10: { http_req_failed: ['rate<0.001'] },
};

export const options = {
  scenarios: { [SCENARIO]: scenarios[SCENARIO] },
  thresholds: thresholdsByScenario[SCENARIO],
  summaryTrendStats: ['avg', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const searchHeaders = { Authorization: `Bearer ${TOKEN}`, Accept: 'application/fhir+json' };
const bookHeaders = { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/fhir+json' };

export default function () {
  const specialty = specialties[Math.floor(Math.random() * specialties.length)];
  const searchRes = http.get(`${BASE_URL}/fhir/Slot?status=free&specialty=${specialty}&_count=20`, {
    headers: searchHeaders,
    tags: { name: 'GET /fhir/Slot' },
  });
  throttled.add(searchRes.status === 429);
  check(searchRes, {
    'slot search returns 200 or 429 under overload': (r) => r.status === 200 || (SCENARIO === 'x10' && r.status === 429),
  });
  if (searchRes.status !== 200) return;

  let slotId = HOT_SLOT;
  if (!slotId || Math.random() > 0.2) {
    const entries = (searchRes.json('entry') || []).map((e) => e.resource.id);
    if (entries.length === 0) return;
    slotId = entries[Math.floor(Math.random() * entries.length)];
  }

  const body = JSON.stringify({
    resourceType: 'Parameters',
    parameter: [{ name: 'slot', valueReference: { reference: `Slot/${slotId}` } }],
  });
  const bookRes = http.post(`${BASE_URL}/fhir/Appointment/$book`, body, {
    headers: { ...bookHeaders, 'Idempotency-Key': uuidv4() },
    tags: { name: 'POST $book' },
  });
  throttled.add(bookRes.status === 429);
  check(bookRes, {
    'booking returns a valid business result': (r) =>
      [200, 201, 409, 422].includes(r.status) || (SCENARIO === 'x10' && r.status === 429),
  });
}
