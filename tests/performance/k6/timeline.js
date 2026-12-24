// NFR-P3 (open a patient record / timeline, p95 <= 500 ms). Load: 15 RPS at peak (workload-analysis §2).
// Run on production-sized UAT with year-1 fake data, after warm-up:
//   k6 run -e BASE_URL=https://api.uat.example.org -e TOKEN=<fake nurse token> -e PATIENTS=<id,id,...> -e SCENARIO=load tests/performance/k6/timeline.js
// PATIENTS: ids of fake patients with about 50 encounters (TC-NFR-P3). SCENARIO: smoke (default) | load (15 RPS, 10 minutes) | x5.
// Token, address and ids are passed via environment variables: never hardcode them.
import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:18000';
const TOKEN = __ENV.TOKEN || '';
const PATIENTS = (__ENV.PATIENTS || '').split(',').filter(Boolean);
const SCENARIO = __ENV.SCENARIO || 'smoke';

const scenarios = {
  smoke: { executor: 'constant-arrival-rate', rate: 2, timeUnit: '1s', duration: '1m', preAllocatedVUs: 5, maxVUs: 20 },
  load: { executor: 'constant-arrival-rate', rate: 15, timeUnit: '1s', duration: '10m', preAllocatedVUs: 20, maxVUs: 100 },
  x5: { executor: 'constant-arrival-rate', rate: 75, timeUnit: '1s', duration: '10m', preAllocatedVUs: 75, maxVUs: 400 },
};

export const options = {
  scenarios: { [SCENARIO]: scenarios[SCENARIO] },
  thresholds: {
    http_req_duration: [SCENARIO === 'x5' ? 'p(95)<1000' : 'p(95)<500'],
    http_req_failed: ['rate<0.001'],
  },
  summaryTrendStats: ['avg', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  if (PATIENTS.length === 0) {
    throw new Error('PATIENTS is empty: pass the ids of fake patients to read.');
  }
}

export default function () {
  const id = PATIENTS[Math.floor(Math.random() * PATIENTS.length)];
  const res = http.get(`${BASE_URL}/api/v1/clinical/patients/${id}/timeline?limit=50`, {
    headers: { Authorization: `Bearer ${TOKEN}`, Accept: 'application/json' },
    tags: { name: 'GET timeline' },
  });
  check(res, { 'status 200': (r) => r.status === 200 });
}
