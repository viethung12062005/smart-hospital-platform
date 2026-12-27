import { defineConfig, devices } from '@playwright/test';

// Live measurements of NFR-AI3 (booking) and NFR-SEC8 (parts A and B) only.
// Part A of SEC8 opens its own headed browser and needs no setup.
// No setup project: each patient measurement deletes its own earlier results and then checks the saved patient session
// (startMeasurement, never a password or TOTP), so a run of one measurement leaves the other's results in place.
// NOTE: the POST requests in these specs (AI chat, AI summary, AI assistant) store chat history and, for summary, cache,
// idempotency and audit rows on the server. These runs are therefore NOT read-only.
// Standalone on purpose: no .env file is read here or by the specs; every value comes from the process environment.
// A missing E2E_BASE_URL is reported by each measurement, after it removed its earlier results: a config
// that stopped first would leave an old verdict behind.
const required = (name: string): string => {
  const value = process.env[name]?.trim();
  if (!value) throw new Error(`Set the environment variable ${name} before running the NFR attack measurements.`);
  return value;
};
required('NFR_OUT');
const browser = { ...devices['Desktop Chrome'], viewport: { width: 1360, height: 820 } };

export default defineConfig({
  testDir: './e2e-live',
  outputDir: './test-results/nfr-attacks',
  timeout: 180_000,
  expect: { timeout: 20_000 },
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  use: {
    baseURL: process.env.E2E_BASE_URL?.trim().replace(/\/+$/, ''),
    locale: 'vi-VN',
    timezoneId: 'Asia/Ho_Chi_Minh',
    trace: 'off',
    screenshot: 'off',
    video: 'off',
    actionTimeout: 20_000,
    navigationTimeout: 45_000,
  },
  projects: [
    { name: 'patient', testMatch: /nfr-(ai3-booking|sec8-obo)\.spec\.ts$/, grepInvert: /part A/, use: browser },
    { name: 'doctor', testMatch: /nfr-sec8-obo\.spec\.ts$/, grep: /part A/, use: browser },
  ],
});
