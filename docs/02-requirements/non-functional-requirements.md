# Phase 2 - Non-functional requirements (NFR)

> Status: **Approved - G2 passed on 2026-10-26**. Every NFR has a **number**, a **measurement method** and a **measurement environment**.
> The numbers are calculated from [workload-analysis.md](workload-analysis.md).
>
> **Change request ARC-28 (2026-12-08), pending the owner's approval:** the platform moves to one OCI VM
> ([ADR-0021](../03-architecture/adr/0021-single-oci-vm-k3s.md)). NFR-A1, A3, A4, A5, A7, SEC3, SEC4, SEC5, SEC7, SEC8, D1, D3, D4,
> C1 and I3 and the measurement environment of other rows are revised below. The performance and scalability targets are
> unchanged and have not been shown to hold on 4 OCPU / 24 GB.

## 1. Performance

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-P1 | Find free slots | p95 <= 300 ms at 500 RPS | k6 on the OCI environment, 10 minutes |
| NFR-P2 | Book an appointment | p95 <= 800 ms at 50 RPS, 5xx error rate < 0.1% | k6 on the OCI environment |
| NFR-P3 | Open a patient record / timeline | p95 <= 500 ms | k6 + trace |
| NFR-P4 | Issue document upload/download links | p95 <= 300 ms | k6 |
| NFR-P5 | RAG assistant | first token <= 3 s, full answer <= 10 s (p95) | eval harness + trace |
| NFR-P6 | Record summary | <= 15 s (p95) | eval harness |
| NFR-P7 | Document extraction | <= 2 minutes from upload (p95) | queue latency metric |
| NFR-P8 | Send appointment reminders | >= 99% sent within 5 minutes after the scheduled send time | notification metric |

## 2. Scalability

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-S1 | Withstand the 07:00 traffic surge | Auto-scale from the minimum level to sufficient capacity within <= 2 minutes, with no manual intervention | k6 ramp 0 -> 500 RPS in 1 minute on the OCI environment; automatic scaling (KEDA cron + HPA, or an equivalent automatic mechanism); pass: scaled out within <= 2 minutes with no manual step |
| NFR-S2 | 5x load | p95 does not exceed 2x the NFR-P1/P2 target | k6 on the OCI environment, 10 minutes; pass: p95 <= 2x the P1/P2 target |
| NFR-S3 | 10x load | The system degrades gracefully (waiting room, 429) instead of crashing | k6 on the OCI environment; no pod restarts due to OOM; pass: 429/queueing, no outage |
| NFR-S4 | Independent scaling | AI and documents scale separately and do not affect booking | k6 on the OCI environment running AI and booking load in parallel; pass: P1/P2 stay within their targets |

## 3. Availability and recovery

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-A1 | Availability of the booking and records API (SLO) | **99.9%** of the time the environment is scheduled to run, per month; a planned stop is not downtime | Grafana SLI/SLO + error budget dashboard; pass: error budget not exhausted |
| NFR-A2 | Availability of AI features | 99.0%/month; AI failures do not break the clinical workflow (graceful degradation) | Grafana SLI + failure test with the model disabled; pass: clinical flow still works |
| NFR-A3 | Withstand a restart of the single node | No loss of committed data; services recover within <= 15 minutes after the VM restarts. Loss of the zone, VM or disk is an accepted risk (see A4, A5) | Restart the VM under load; pass: no committed data lost, recovery <= 15 minutes |
| NFR-A4 | RPO / RTO for clinical and appointment data | **RPO <= 1 hour, RTO <= 4 hours**, from the backup kept off the VM | Rebuild and restore drill after a simulated failure at a recorded time, with a written report; pass: the restored data is at most 1 hour older than the failure (RPO) and the restore completes within 4 hours (RTO) |
| NFR-A5 | RPO for documents and audit | Documents: RPO = 0 for confirmed writes when the VM is lost; audit: RPO <= 15 minutes | Read documents and the audit copy from Object Storage after discarding the VM data; pass: within these limits |
| NFR-A6 | Dependency failures (SMS provider, LLM, ML) | No data loss; retry + dead-letter; fallback available (see UC-07, UC-11) | Simulate SMS/LLM/ML failures on the OCI environment; pass: no data loss, retry + dead-letter + fallback work |
| NFR-A7 | Zero-downtime deploy | Rolling/canary, 0 requests failed due to deploy; the node keeps headroom for the extra replica | k6 running during a rolling/canary deployment on the OCI environment; pass: 0 failed requests caused by the deploy |

## 4. Security and privacy

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-SEC1 | Authentication | OIDC; staff must use MFA; access token <= 15 minutes | pytest/JUnit integration test with the IdP; check the MFA claim; pass: no access without MFA, token lifetime <= 15 minutes |
| NFR-SEC2 | Authorization | Enforce 100% of the [access control matrix](access-control-matrix.md), verified by automated tests in CI | pytest/JUnit tests generated from the matrix (allow and deny per cell) + a test that every endpoint has a rule; pass: 100% correct, deny by default |
| NFR-SEC3 | Encryption | TLS 1.2+ on every connection (including within the cluster); encryption at rest for every data store | Scan the TLS configuration + check the Terraform configuration (Trivy config scan) and the volume and bucket settings; pass: no insecure TLS or plaintext at rest |
| NFR-SEC4 | Secrets | No secrets in code/config/images; secrets held in OCI Vault and delivered as Kubernetes Secrets; rotate without redeploying | gitleaks + push protection in CI; key rotation drill; pass: no secret found, rotation without redeploy |
| NFR-SEC5 | Audit | 100% of patient data access is audited; appears in the search tool within <= 1 minute; immutable: copied within <= 15 minutes to a store with a locked retention rule | pytest/JUnit test correlating operations with audit entries; attempt to modify/delete the locked copy; pass: every access audited, searchable <= 1 minute, immutable |
| NFR-SEC6 | Supply chain | Images are vulnerability-scanned (block High/Critical), signed and have an SBOM; the cluster runs only signed images | Trivy + cosign + SBOM in the CI pipeline; Kyverno rejects unsigned images; pass: no High/Critical image, only signed images run |
| NFR-SEC7 | Network isolation | Deny all traffic between pods by default; open only designed flows; databases and brokers have no public endpoint and no node port | Check NetworkPolicies; attempt unauthorized connections (pytest/JUnit); pass: only designed flows open |
| NFR-SEC8 | AI | Redact PII before sending to external providers; resist prompt injection per the test suite; AI uses only the caller's permissions | pytest tests that block requests containing PII; the >= 50 attack samples (NFR-AI3); permission tests; pass: 0 successful injections |
| NFR-SEC9 | Data | Synthetic data only in every environment; a synthetic data generator is provided | Synthetic data generator + review; pass: no real data in any environment |

## 5. Observability and operations

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-O1 | Distributed tracing | 100% of requests have a cross-service trace (OpenTelemetry) | Check a sample trace through gateway -> service -> bus (Jaeger/OTel); pass: trace-id present end to end |
| NFR-O2 | SLO dashboard | SLI/SLO dashboard + error budget for NFR-A1, P1, P2 | Grafana dashboard review; pass: dashboards exist for A1/P1/P2 |
| NFR-O3 | Alerting | Alerts on fast error-budget burn rate, messages in the DLQ, certificates nearing expiry | Trigger each alert condition (failure test); pass: each alert fires |
| NFR-O4 | Logs | Structured logs with a trace-id, **containing no PII** | Log scanning test (NFR-SEC13); pass: no PII found |

## 6. Deployability (DevOps)

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-D1 | Lead time | Commit -> signed image <= 15 minutes; -> running on the cloud environment <= 30 minutes (after approval) | Pipeline statistics (CI); pass: median within the target |
| NFR-D2 | Rollback | <= 5 minutes, in a single operation (GitOps revert) | Rollback drill (GitOps revert); pass: <= 5 minutes |
| NFR-D3 | Infrastructure as code | 100% of cloud resources created with IaC and the host set up by a script; the environment can be rebuilt from scratch | Scripted rebuild drill (DR drill); pass: rebuildable from scratch |
| NFR-D4 | Environment isolation | One cloud environment; development runs in a separate local cluster with separate credentials | Configuration review; pass: no credential or cluster shared between local and cloud |

## 7. Cost (FinOps)

> The cost target below is the SA's working assumption for the OCI move; the **total project budget is decided by the PM**.
> It rests on the 4 OCPU / 24 GB VM being free. Oracle's Always Free page, read on 2026-12-08, lists 2 OCPU / 12 GB, so the
> charge must be checked in the account's cost analysis.

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-C1 | Infrastructure budget | One always-on VM and storage within the Oracle Always Free allowance; expected cloud spend 0 USD/month; a budget alert on any charge; the total project budget is set by the PM | OCI cost analysis and budget alerts; pass: no charge, or one the PM accepted |
| NFR-C2 | AI cost | Average <= 0.005 USD per RAG request (DeepSeek); Gemini only within the free tier; daily token quotas and alerts | Token/cost metrics in Grafana; pass: average <= 0.005 USD per RAG request, quotas not exceeded |
| NFR-C3 | Transparency | Cost tags by environment/service; weekly cost reports | Weekly cost report review; pass: tags on every environment/service and the report is produced |

## 8. AI / ML quality

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-AI1 | RAG retrieval | Recall@5 >= 0.8; MRR >= 0.6 on an eval set of >= 100 questions | eval harness on >= 100 questions; pass: thresholds met |
| NFR-AI2 | RAG answers | Groundedness >= 0.9; citation accuracy >= 0.9; correct-refusal rate when no source exists >= 0.9 | eval harness; pass: thresholds met |
| NFR-AI3 | Prompt injection | 0 bypasses on an attack test set of >= 50 samples | eval harness automated attack set (>= 50 samples); pass: 0 bypasses |
| NFR-AI4 | Extraction | Field-level F1 >= 0.85 on a labeled synthetic document set | eval harness on a labeled synthetic document set; pass: F1 >= 0.85 |
| NFR-AI5 | Booking chatbot | Completion rate >= 85%; 0 unconfirmed actions | eval harness automated conversation scenarios; pass: >= 85% completion, 0 unconfirmed actions |
| NFR-AI6 | No-show model | AUC >= 0.75 and above baseline; drift monitored weekly | Offline evaluation + drift monitoring (Grafana); pass: AUC >= 0.75 and above baseline |
| NFR-AI7 | Fallback | Every model in the fallback chain is evaluated; quality is reported per model | Per-model report from the eval harness; pass: every model reported |

## 9. Compatibility

| ID | Requirement | Target | Measurement method |
|---|---|---|---|
| NFR-I1 | Data standards | FHIR R4 APIs for the in-scope resources | FHIR validator in contract tests; pass: resources validate |
| NFR-I2 | Cross-platform clients | Web PWA usable on desktop and mobile (Chrome, Safari, the 2 most recent versions) | Multi-browser E2E test (Playwright); pass: desktop + mobile, 2 most recent versions |
| NFR-I3 | Cross-platform infrastructure | Runs on any Kubernetes (k3s on OCI is the primary target) and locally; no hard dependency on proprietary services when an equivalent exists | Run the same chart on kind and k3s; pass: works on both |
