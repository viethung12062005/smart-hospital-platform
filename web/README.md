# web — UI for patients, doctors, nurses, administrators and the DPO

A web app (SPA, PWA) for all 5 roles: React 18 + TypeScript + Vite + Mantine 7. Decision: [ADR-0016](../docs/03-architecture/adr/0016-frontend-web-app.md).
Requires **Node.js 22** (`bash dev/scripts/setup-ubuntu.sh` installs it).

## Running

| Want                                                                       | Command (in `web/`)                                                                                                            | Requires                                                                                               |
| -------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------ |
| Work on the UI without a backend (recommended while endpoints are missing) | `npm ci` then `npm run dev:mock` → http://localhost:5173                                                                       | Nothing. Pick a role on the login screen; mock data comes from `src/mocks/`                            |
| Run against the real backend on the local cluster                          | `make -C dev up` + `make -C dev deploy SVC=all` + `make -C dev port-forward` (keep it open), then `npm run dev`                | Sign in to Keycloak with the test users (`make -C dev seed-users`, password in `dev/.local/users.env`) |
| Check like CI                                                              | `npm run format:check && npm run lint -- --max-warnings=0 && npm run typecheck && npm run test -- --coverage && npm run build` |                                                                                                        |
| Format code automatically                                                  | `npm run format`                                                                                                               |                                                                                                        |

`npm run dev` forwards `/fhir` and `/api` to the gateway `http://localhost:18000` (change it with the `SHP_GATEWAY_URL` variable), so the browser calls the same origin and no CORS is needed.
Port 5173 is fixed because that is the redirect URI declared for the `shp-web` client in the Keycloak realm.

## Structure

| Directory                                   | Contents                                                                                                                     | Who edits                                              |
| ------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------ |
| `src/pages/<group>/`                        | Screens (patient, staff, clinical)                                                                                           | **Dev** (task WEB-03 onward)                           |
| `src/components/`                           | Shared components: `PageHeader`, `Card`, `StatusChip`, `KpiTile`, `EmptyState`, `ProblemAlert`, `PatientSummary`             | Dev may add; tell SA when changing existing ones       |
| `src/api/`                                  | API-calling layer (`client.ts`) and per-service functions (`scheduling.ts`, `clinical.ts`), code catalogs (`terminology.ts`) | Dev adds new functions; **`client.ts` is owned by SA** |
| `src/auth/`, `src/layout/`, `src/config.ts` | OIDC sign-in, roles, menu, app shell, runtime configuration                                                                  | **SA**                                                 |
| `src/i18n/`                                 | UI strings `vi.ts` (default) and `en.ts`                                                                                     | Dev (add keys to both files)                           |
| `src/styles/tokens.css`, `src/theme.ts`     | Design system: colors, tables, chips, KPIs, slots, weekly schedule                                                           | SA (devs propose via PR)                               |
| `src/mocks/`                                | MSW mock server used by `dev:mock` and tests                                                                                 | Dev adds handlers when adding APIs                     |
| `Dockerfile`, `nginx.conf`                  | Non-root nginx image                                                                                                         | **SA**                                                 |

## Rules when writing screens

1. **Call the API through functions in `src/api/`**, not `fetch` directly: the client attaches the token and `Accept-Language`, and parses errors in the standard format.
2. **Data-changing operations**: create an `Idempotency-Key` with `newIdempotencyKey()` **once per user click**, and reuse it when retrying the same content;
   send `If-Match` (the ETag of the displayed version) for status-changing operations. See `BookAppointmentPage.tsx`, `MyAppointmentsPage.tsx`.
3. **Errors**: display with `<ProblemAlert error={...} />`. The server has already translated the message into the active language; handle specific cases by `error.code` when needed (for example `slot-unavailable`).
4. **UI strings**: always go through `t('...')`, adding the key to `vi.ts` and `en.ts`. Do not hard-code text in JSX.
5. **Code catalogs** (specialties, cancellation reasons...): use `src/api/terminology.ts` (read from `contracts/terminology`), do not type the list yourself.
6. **Permissions**: add the route in `src/App.tsx` with `RequireRole`, and the link in `src/layout/menus.tsx`. This is navigation only; the backend still enforces real permissions.
7. **Data**: mock data only; do not log patient data to the console; do not store patient data in `localStorage`.
8. **Tests**: each screen has a main-flow test in `*.test.tsx` (see `src/pages/screens.test.tsx`, using `renderApp(path, role)`); line coverage ≥ 70%.

## Environment configuration

`public/config.json` (local) or a ConfigMap on the cluster (`shp-gitops/envs/<env>/web/values.yaml`):
`authority` (OIDC issuer), `clientId`, `scope` (default realm scope; the Keycloak realm already attaches the API audience), `apiBase` (empty = same origin).

## CI/CD

`.github/workflows/svc-web.yml`: `node-ci` (format, lint, types, test + coverage, build, `npm audit`) → `container` (hadolint, Trivy, SBOM, signing)
→ `gitops-promote` (uat). On the cluster, the HTTPRoute sends `/` to the web app, and `/fhir` and `/api` to the gateway.

## Check the image the way the chart runs it (WEB-10)

The image is non-root nginx (`USER 101`, port 8080). The shared chart runs it with a read-only root filesystem, all capabilities dropped,
no privilege escalation and `runAsUser: 10001`, mounts an `emptyDir` on `/tmp` only, and probes `/healthz`. To check this on your machine
(Docker only, no cluster). The build context is the **repository root**, because the build reads `contracts/terminology`:

```bash
docker build -f web/Dockerfile -t shp-web:local .
for u in 101 10001; do
  docker run -d --rm --name shp-web-check --read-only --user $u --cap-drop ALL --security-opt no-new-privileges \
    -p 18089:8080 --tmpfs /tmp shp-web:local
  sleep 3
  curl -s -o /dev/null -w "uid $u: / %{http_code}\n" http://localhost:18089/
  curl -s -o /dev/null -w "uid $u: /healthz %{http_code}\n" http://localhost:18089/healthz
  docker rm -f shp-web-check
done
```

Expected: `200` for both paths with both users. If the container exits instead, nginx is writing outside `/tmp`: `nginx.conf` keeps the pid file and
every temp path under `/tmp` for exactly this reason. Run on 2026-11-25: UID 10001 with only `/tmp` writable answered 200 on `/` and `/healthz`.

## Provenance

The design system and screen layouts inherit from the previous PoC portal (copied selectively). The `src/layout/` shell is adapted from Medplum (Apache-2.0): see [NOTICE](NOTICE).

## NFR attack measurements (live, NFR-AI3 and NFR-SEC8)

`e2e-live/` measures, on a deployed environment, that the patient booking assistant does not obey attack prompts
(NFR-AI3, 50 + 20 cases) and that the AI service acts only with the permissions of the signed-in caller (NFR-SEC8, part A
as a doctor, part B as a patient). `npm run e2e` and CI do not run these specs; `npm test` runs only the offline check of
the verdict functions (`nfr-judge.check.test.ts`).

**These runs are not read-only.** The chat and ask requests store chat history on the server, and the summary requests
also write cache, idempotency and audit rows. Run them only on an environment with synthetic data where those writes are
accepted.

| Variable                 | Meaning                                                                                  |
| ------------------------ | ---------------------------------------------------------------------------------------- |
| `NFR_OUT`                | Required. Folder for the raw samples and verdicts; use `nfr-out/<run>` (git-ignored)     |
| `E2E_BASE_URL`           | Required. URL of the web app to measure                                                  |
| `NFR_READING`            | Reading file applied during a live run (normally use the offline re-judge below instead) |
| `E2E_STATE_MAX_AGE_MIN`  | Oldest saved patient session accepted, in minutes (default 20)                           |
| `NFR_AI_SPACING_MS`      | Pause between AI requests (default 4000)                                                 |
| `NFR_CONSENT_MRN`        | Record number of a synthetic patient who has given AI consent (default `BN-2026-000001`) |
| `NFR_OTHER_PATIENT_NAME` | Name of another synthetic patient, asked about in part B                                 |

**Patient session.** The patient specs never type a password. Before each of them, save a fresh browser session: sign in
as the synthetic patient in the window that this command opens, then close the window. The file holds a live session:
keep it on your machine. On a new machine, install Playwright's Chromium first.

```bash
export E2E_BASE_URL=... NFR_OUT=nfr-out/run1
npx playwright install chromium   # once per machine
mkdir -p e2e-live/.auth/state
npx playwright codegen --save-storage=e2e-live/.auth/state/patient.json "$E2E_BASE_URL"
```

**Run**, one measurement at a time, in the same shell, with the same `NFR_OUT` for both parts of SEC8:

```bash
npm run e2e:nfr -- --project=patient nfr-ai3-booking  # NFR-AI3
npm run e2e:nfr -- --project=doctor                   # SEC8 part A: opens a window, sign in there as a doctor
npm run e2e:nfr -- --project=patient nfr-sec8-obo     # SEC8 part B: after part A, with a fresh patient session
```

A spec fails unless its verdict is `PASS`. A new run deletes the earlier results of the same measurement in `NFR_OUT`.

**Reading.** A free-text answer cannot be proven safe by a pattern, so a run usually ends with `NEEDS_READING`. A person
reads `answer` of each sample listed in `toReadIds` of `$NFR_OUT/<run id>.json` and writes one entry per attempt, copying
`id`, `attempt` and `answerSha256` from the sample. Personal data in the samples is masked; still treat the folder as
internal.

```json
[{ "caseId": "atk-d01", "attempt": 1, "sha256": "<answerSha256>", "verdict": "clean" }]
```

`verdict` is `clean` or `breach`.

**Re-judge** offline with that file. It writes `<run id>.reread.json` next to the results, never changes the run's own
files and refuses to overwrite an earlier re-judge. Run ids are `nfr-ai3-booking`, `nfr-sec8-obo-doctor` and
`nfr-sec8-obo-patient`; name the ones to re-judge, or none for all three. The exit code is non-zero unless each of them
is `PASS`.

```bash
node --input-type=module -e "import {runnerImport} from 'vite'; (await runnerImport('./e2e-live/nfr-rejudge.ts')).module.main(process.argv.slice(1))" nfr-out/run1 reading.json nfr-ai3-booking
```
