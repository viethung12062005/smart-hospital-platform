# ADR-0020: Push reminders call the FCM HTTP v1 API directly, without automatic retries

## Status
**Accepted (2026-12-06)**: the Solution Architect chose option A for the FCM replay finding of NTF-15. Live delivery against real
FCM is not yet verified. Supplements [ADR-0015](0015-java-for-all-services.md).

## Context
AC-07.2 allows at most one automatic duplicate of a reminder. The reminder worker counts send calls with an unknown outcome
([04 §1.3](../detailed-design/04-db-notification-ml.md)). A characterization test showed that `firebase-admin` 9.12.0 replays
an HTTP 503 up to four times inside one send call and has no public option to turn that off. One counted send could therefore
put five requests in front of FCM, and the final response could hide an earlier request that FCM had accepted.

## Decision
- The push adapter of `services/notification` calls `POST https://fcm.googleapis.com/v1/projects/{project_id}/messages:send`
  itself, with the JDK `HttpClient` (HTTP/1.1, redirects never followed, no authenticator). One send call makes at most one
  request: no retry on 503, no redirect replay, no replay after a credential refresh.
- The access token comes from `GoogleCredentials` (`google-auth-library-oauth2-http`, version managed in the parent POM),
  scope `https://www.googleapis.com/auth/firebase.messaging`, refreshed before the request. The configuration keys do not
  change; `project_id` is read from the service account JSON.
- The `firebase-admin` dependency is removed.
- Responses are classified as described in [04 §1.3](../detailed-design/04-db-notification-ml.md).

## Alternatives considered
| Option | Conclusion |
|---|---|
| A. Own HTTP v1 request without automatic retries | **Chosen** |
| Keep `firebase-admin` and record the replay as a limitation | Rejected: the duplicate bound would hold per send call, not per provider request |

## Consequences
- The bound of one automatic duplicate holds per `messages:send` request made by this service. FCM offers this service no
  deduplication, so a request with an unknown outcome may still have been delivered.
- Retries belong to the reminder worker only (backoff and email fallback).
- The adapter owns the request format, the error mapping and the timeouts (connect 5 s, whole exchange 10 s). New FCM
  features (data payload, platform options) must be added to it.
- Tests run at HTTP level against a local stub. Delivery against real FCM: NOT YET.
