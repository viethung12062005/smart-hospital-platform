"""Appointment event consumer and no-show scoring (ML-06, ML-07; 04 §2.4).

Each event is processed in ONE transaction together with the inbox mark: update `appointment_facts`, `patient_stats`,
write `predictions` and the `shp.ml.no-show-scored.v1` outbox event. Events with a `version` ≤ the stored version
are ignored (redelivery, out of order). An appointment that ended (E2, E3, E5) before its booking arrived is remembered
in `appointment_state`; the late booking is then recorded with that outcome and not scored. The same collection keeps
the link from a replaced appointment to its replacement (E3) and, under `merged:<patientId>`, the target of a patient
merge (E7), so that events delivered late still reach the right appointment and patient.
No production model yet: appointments are still recorded, just not scored
(AC-15.1: an ML failure must not affect reminders). No PII: only IDs, 10-year age band and timestamps.
"""

import uuid
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from typing import Any

from pymongo import MongoClient, ReturnDocument
from pymongo.client_session import ClientSession
from pymongo.database import Database

from shp_ml.consent import ConsentChecker, ConsentState, FailClosedConsentChecker
from shp_ml.features import LATE_CANCEL, PatientStats, features_for
from shp_ml.metrics import EVENTS, HIGH_RISK, SCORING_SKIPPED
from shp_ml.model import MODEL_NAME
from shp_ml.serving import ModelHolder, Scored
from shp_platform import audit, events, mongo

BOOKED = "shp.scheduling.appointment-booked.v1"
CANCELLED = "shp.scheduling.appointment-cancelled.v1"
RESCHEDULED = "shp.scheduling.appointment-rescheduled.v1"
STATUS = "shp.scheduling.appointment-status-changed.v1"
MERGED = "shp.clinical.patient-merged.v1"
CONSENT_CHANGED = "shp.clinical.consent-changed.v1"
TYPES = [BOOKED, CANCELLED, RESCHEDULED, STATUS, MERGED, CONSENT_CHANGED]
SCORED = "shp.ml.no-show-scored.v1"
MERGED_KEY = "merged:"  # appointment_state _id prefix; appointment IDs are UUIDs and cannot collide with it

Doc = dict[str, Any]


def ts(value: str) -> datetime:
    return datetime.fromisoformat(value.replace("Z", "+00:00")).astimezone(UTC)


def iso(value: datetime) -> str:
    return _aware(value).astimezone(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")


def _aware(value: datetime) -> datetime:
    return value if value.tzinfo else value.replace(tzinfo=UTC)  # pymongo returns naive datetimes (UTC)


class NoShowConsumer:
    def __init__(
        self,
        client: MongoClient[Doc],
        db: Database[Doc],
        holder: ModelHolder,
        consumer: str = "ml",
        consent_checker: ConsentChecker | None = None,
    ) -> None:
        self.client = client
        self.db = db
        self.holder = holder
        self.consumer = consumer
        self.consent_checker: ConsentChecker = consent_checker or FailClosedConsentChecker()
        self._handlers: dict[str, Callable[[ClientSession, dict[str, Any]], None]] = {
            BOOKED: self._booked,
            CANCELLED: self._cancelled,
            RESCHEDULED: self._rescheduled,
            STATUS: self._status,
            MERGED: self._merged,
            CONSENT_CHANGED: self._consent_changed,
        }

    def handle(self, event: dict[str, Any]) -> None:
        """Called from shp_platform.events.consume (schema already validated). Error → transaction rollback → retry or
        DLQ."""
        handler = self._handlers.get(event["type"])
        if handler is None:
            raise events.PermanentError(f"unregistered type: {event['type']}")
        processed = mongo.handle_once(self.client, self.db, self.consumer, event, lambda s: handler(s, event))
        EVENTS.labels(type=event["type"].split(".")[2], outcome="processed" if processed else "duplicate").inc()

    # ---------------- E1 ----------------
    def _booked(self, s: ClientSession, evt: dict[str, Any]) -> None:
        d = evt["data"]
        fact = {
            "_id": d["appointmentId"],
            "patientId": self._current_patient(s, d["patientId"]),
            "practitionerId": d["practitionerId"],
            "specialty": d["specialty"],
            "channel": d["channel"],
            "ageBand": d.get("ageBand") or "unknown",
            "bookedAt": ts(d["bookedAt"]),
            "startAt": ts(d["start"]),
            "outcome": "pending",
            "version": int(d["version"]),
        }
        self._record(s, fact)

    # ---------------- E3 ----------------
    def _rescheduled(self, s: ClientSession, evt: dict[str, Any]) -> None:
        d = evt["data"]
        patient_id = self._current_patient(s, d["patientId"])
        old = self.db.appointment_facts.find_one({"_id": d["oldAppointmentId"]}, session=s)
        if old is None:
            # no version: E3 carries the version of the new appointment only
            self._remember_end(s, d["oldAppointmentId"], patient_id, "cancelled", ts(evt["time"]), 0)
        elif old["outcome"] == "pending":
            # rescheduling is not a late cancellation: do not increment lateCancelTotal
            self.db.appointment_facts.update_one(
                {"_id": old["_id"]}, {"$set": {"outcome": "cancelled", "outcomeAt": ts(evt["time"])}}, session=s
            )
        # also when the old one is already booked: its booking data may still be incomplete and be corrected later
        self.db.appointment_state.update_one(
            {"_id": d["oldAppointmentId"]},
            {"$set": {"newAppointmentId": d["newAppointmentId"]}},
            upsert=True,
            session=s,
        )
        fact = {
            "_id": d["newAppointmentId"],
            "patientId": patient_id,
            "practitionerId": d["practitionerId"],
            "specialty": d["specialty"],
            "channel": old["channel"] if old else "web",
            "ageBand": old["ageBand"] if old else "unknown",
            "bookedAt": ts(evt["time"]),
            "startAt": ts(d["newStart"]),
            "outcome": "pending",
            "version": int(d["version"]),
        }
        self._record(s, fact)

    # ---------------- E2 ----------------
    def _cancelled(self, s: ClientSession, evt: dict[str, Any]) -> None:
        d = evt["data"]
        patient_id = self._current_patient(s, d["patientId"])
        fact = self.db.appointment_facts.find_one({"_id": d["appointmentId"]}, session=s)
        if fact is not None and (fact["outcome"] != "pending" or int(d["version"]) <= fact.get("version", 0)):
            return
        if fact is not None:
            self.db.appointment_facts.update_one(
                {"_id": fact["_id"]},
                {"$set": {"outcome": "cancelled", "outcomeAt": ts(d["cancelledAt"]), "version": int(d["version"])}},
                session=s,
            )
        elif not self._remember_end(
            s, d["appointmentId"], patient_id, "cancelled", ts(d["cancelledAt"]), int(d["version"])
        ):
            return
        if float(d["hoursBeforeStart"]) < LATE_CANCEL.total_seconds() / 3600:
            self._inc(s, patient_id, {"lateCancelTotal": 1})

    # ---------------- E5 ----------------
    def _status(self, s: ClientSession, evt: dict[str, Any]) -> None:
        d = evt["data"]
        new = d["newStatus"]
        if new not in ("fulfilled", "noshow"):
            return
        patient_id = self._current_patient(s, d["patientId"])
        fact = self.db.appointment_facts.find_one({"_id": d["appointmentId"]}, session=s)
        if fact is not None:
            if fact["outcome"] != "pending" or int(d["version"]) <= fact.get("version", 0):
                return
            self.db.appointment_facts.update_one(
                {"_id": fact["_id"]},
                {"$set": {"outcome": new, "outcomeAt": ts(d["changedAt"]), "version": int(d["version"])}},
                session=s,
            )
        elif not self._remember_end(s, d["appointmentId"], patient_id, new, ts(d["changedAt"]), int(d["version"])):
            return
        at = _aware(fact["startAt"]) if fact else ts(d["changedAt"])
        if new == "noshow":
            self._inc(s, patient_id, {"bookedTotal": 1, "noshowTotal": 1}, {"lastNoshowAt": at})
        else:
            self._inc(s, patient_id, {"bookedTotal": 1, "fulfilledTotal": 1}, {"lastVisitAt": at})

    # ---------------- E7 ----------------
    def _merged(self, s: ClientSession, evt: dict[str, Any]) -> None:
        d = evt["data"]
        src = d["sourcePatientId"]
        if src == d["targetPatientId"]:
            return
        dst = self._current_patient(s, d["targetPatientId"])  # the target's own merge may have arrived first
        if dst == src:  # merged back: the target is current again
            dst = d["targetPatientId"]
            self.db.appointment_state.delete_one({"_id": MERGED_KEY + dst}, session=s)
        stats = self.db.patient_stats.find_one({"_id": src}, session=s)
        if stats is not None:
            inc = {k: int(stats.get(k, 0)) for k in ("bookedTotal", "fulfilledTotal", "noshowTotal", "lateCancelTotal")}
            mx = {k: _aware(stats[k]) for k in ("lastNoshowAt", "lastVisitAt") if stats.get(k)}
            self._inc(s, dst, inc, mx)
            self.db.patient_stats.delete_one({"_id": src}, session=s)
        self.db.appointment_facts.update_many({"patientId": src}, {"$set": {"patientId": dst}}, session=s)
        self.db.predictions.update_many({"patientId": src}, {"$set": {"patientId": dst}}, session=s)
        # includes the earlier merges that ended at src
        self.db.appointment_state.update_many({"patientId": src}, {"$set": {"patientId": dst}}, session=s)
        self.db.appointment_state.update_one(
            {"_id": MERGED_KEY + src}, {"$set": {"patientId": dst}}, upsert=True, session=s
        )
        # an end counted before this merge may have been computed without the appointments of the other ID
        for outcome in ("noshow", "fulfilled"):
            self._recompute_last_at(s, dst, outcome)

    # ---------------- E13 ----------------
    def _consent_changed(self, s: ClientSession, evt: dict[str, Any]) -> None:
        d = evt["data"]
        if d.get("purpose") != "ai-processing":
            return
        pid = str(d["patientId"])
        version = int(d["version"])
        existing = self.db.patient_consents.find_one({"_id": pid}, {"version": 1}, session=s)
        if existing is not None and version <= int(existing.get("version", 0)):
            return
        self.db.patient_consents.replace_one(
            {"_id": pid},
            {
                "_id": pid,
                "aiProcessing": d["status"] == "granted",
                "version": version,
                "termsVersion": d["termsVersion"],
                "recordedAt": ts(d["recordedAt"]),
            },
            upsert=True,
            session=s,
        )

    # ---------------- helpers ----------------
    def _current_patient(self, s: ClientSession, patient_id: str) -> str:
        """The ID an event's patient has now: an event published before a merge may arrive after it."""
        merged = self.db.appointment_state.find_one({"_id": MERGED_KEY + patient_id}, session=s)
        return str(merged["patientId"]) if merged else patient_id

    def _record(self, s: ClientSession, fact: dict[str, Any]) -> None:
        """Store a booked appointment (E1, the new one of E3) and score it, unless it has already ended."""
        cur = self.db.appointment_facts.find_one({"_id": fact["_id"]}, {"version": 1, "outcome": 1}, session=s)
        # an ended (or replaced) appointment is final: no event of any version makes it pending again
        if cur is not None and (cur["outcome"] != "pending" or fact["version"] <= int(cur.get("version", 0))):
            return
        # The booking and an early end both write this one document: handled at the same moment on two replicas, one of
        # them gets a write conflict and sees the other on retry. Writing two different documents would let both commit.
        state = self.db.appointment_state.find_one_and_update(
            {"_id": fact["_id"]},
            {"$set": {"booked": True}},
            upsert=True,
            return_document=ReturnDocument.AFTER,
            session=s,
        )
        assert state is not None  # upsert returning the document after the update
        ended = "outcome" in state
        if ended:
            fact.update(
                patientId=state["patientId"],  # follows a patient merge (E7) that happened in between
                outcome=state["outcome"],
                outcomeAt=state["outcomeAt"],
                version=max(fact["version"], state["version"]),
            )
        self.db.appointment_facts.replace_one({"_id": fact["_id"]}, fact, upsert=True, session=s)
        if not ended:
            self._score(s, fact)
        elif state["outcome"] in ("noshow", "fulfilled"):
            self._recompute_last_at(s, fact["patientId"], state["outcome"])
        self._copy_to_replacements(s, fact, state.get("newAppointmentId"))

    def _copy_to_replacements(self, s: ClientSession, fact: dict[str, Any], next_id: str | None) -> None:
        """A replacement (E3) has the channel and ageBand of the appointment it replaces. When that one is recorded
        after the reschedule, copy them along the chain; score a pending, future appointment again only if they
        differ from what it had (under the same model version the stored prediction is overwritten; an E10 event that
        was already sent is not withdrawn). Reuse the history features stored by the first scoring so later outcomes
        or merges do not leak into the re-scored features."""
        copied = {"channel": fact["channel"], "ageBand": fact["ageBand"]}
        seen = {fact["_id"]}
        while next_id is not None and next_id not in seen:
            seen.add(next_id)
            nxt = self.db.appointment_facts.find_one({"_id": next_id}, session=s)
            if nxt is None:
                return
            if any(nxt[key] != value for key, value in copied.items()):
                self.db.appointment_facts.update_one({"_id": next_id}, {"$set": copied}, session=s)
                nxt.update(copied)
                if nxt["outcome"] == "pending" and _aware(nxt["startAt"]) > datetime.now(UTC):
                    prev = self.db.predictions.find_one(
                        {"appointmentId": next_id, "shadow": False},
                        {"features": 1},
                        sort=[("predictedAt", -1)],
                        session=s,
                    )
                    self._score(s, nxt, prev["features"] if prev is not None else None)
            state = self.db.appointment_state.find_one({"_id": next_id}, session=s)
            next_id = state.get("newAppointmentId") if state else None

    def _recompute_last_at(self, s: ClientSession, patient_id: str, outcome: str) -> None:
        """Recompute lastNoshowAt / lastVisitAt after a late booking supplies the real startAt.

        An early E5 temporarily records changedAt because startAt is unknown. Once the booking arrives,
        appointment_state has booked=True and appointment_facts holds startAt, so taking the max over booked
        facts (startAt) and any still-unbooked early ends (outcomeAt) converges to the booking-first value
        without moving behind a newer appointment or double-counting.
        """
        field = "lastNoshowAt" if outcome == "noshow" else "lastVisitAt"
        best: datetime | None = None
        fact = self.db.appointment_facts.find_one(
            {"patientId": patient_id, "outcome": outcome},
            {"startAt": 1},
            sort=[("startAt", -1)],
            session=s,
        )
        if fact is not None:
            best = _aware(fact["startAt"])
        state = self.db.appointment_state.find_one(
            {"patientId": patient_id, "outcome": outcome, "booked": {"$ne": True}},
            {"outcomeAt": 1},
            sort=[("outcomeAt", -1)],
            session=s,
        )
        if state is not None:
            state_at = _aware(state["outcomeAt"])
            best = state_at if best is None or state_at > best else best
        if best is not None:
            self.db.patient_stats.update_one(
                {"_id": patient_id},
                {"$set": {field: best, "updatedAt": datetime.now(UTC)}},
                upsert=True,
                session=s,
            )

    def _remember_end(
        self, s: ClientSession, appointment_id: str, patient_id: str, outcome: str, at: datetime, version: int
    ) -> bool:
        """An end whose booking has not arrived; False if the appointment had already ended. Not an
        `appointment_facts` row: the end events do not carry what that collection requires (specialty, channel, ...)."""
        res = self.db.appointment_state.update_one(
            {"_id": appointment_id},
            {"$setOnInsert": {"patientId": patient_id, "outcome": outcome, "outcomeAt": at, "version": version}},
            upsert=True,
            session=s,
        )
        return res.upserted_id is not None

    def _inc(
        self, s: ClientSession, patient_id: str, inc: dict[str, int], mx: dict[str, datetime] | None = None
    ) -> None:
        update: dict[str, Any] = {"$inc": inc, "$set": {"updatedAt": datetime.now(UTC)}}
        if mx:
            update["$max"] = mx
        self.db.patient_stats.update_one({"_id": patient_id}, update, upsert=True, session=s)

    def stats_for(self, patient_id: str, s: ClientSession | None = None) -> PatientStats:
        doc = self.db.patient_stats.find_one({"_id": patient_id}, session=s) or {}
        last = doc.get("lastNoshowAt")
        return PatientStats(
            booked_total=int(doc.get("bookedTotal", 0)),
            noshow_total=int(doc.get("noshowTotal", 0)),
            late_cancel_total=int(doc.get("lateCancelTotal", 0)),
            last_noshow_at=_aware(last) if last else None,
        )

    def _score(self, s: ClientSession, fact: dict[str, Any], prior_features: dict[str, Any] | None = None) -> None:
        pid = str(fact["patientId"])
        consent_state = self.consent_checker.check_ai_processing(pid)
        if consent_state != ConsentState.GRANTED:
            reason = "consent-required" if consent_state == ConsentState.DENIED else "consent-unavailable"
            outcome = "denied" if consent_state == ConsentState.DENIED else "error"
            SCORING_SKIPPED.labels(reason=reason).inc()
            try:
                pid_uuid: uuid.UUID | None = uuid.UUID(pid)
            except ValueError:
                pid_uuid = None
            rec = audit.build(
                service="ml",
                action="ai-query",
                outcome=outcome,
                actor_subject="svc-ml",
                actor_role="system",
                resource=f"Patient/{pid}",
                patient_id=pid_uuid,
                purpose_of_use="HOPERAT",
                reason=reason,
            )
            mongo.add_to_outbox(self.db, s, audit.to_event(rec))
            return
        if prior_features is not None:
            feats = {**prior_features, "channel": fact["channel"], "age_band": fact["ageBand"]}
        else:
            feats = features_for(
                fact["bookedAt"],
                fact["startAt"],
                fact["specialty"],
                fact["channel"],
                fact["ageBand"],
                self.stats_for(fact["patientId"], s),
            )
        result = self.holder.score(feats)
        if result is None:
            SCORING_SKIPPED.labels(reason="no-production-model").inc()
            return
        now = datetime.now(UTC)
        self._save(s, fact, feats, result, now, shadow=False)
        HIGH_RISK.labels(model_version=result.model_version, high_risk=str(result.high_risk).lower()).inc()
        mongo.add_to_outbox(
            self.db,
            s,
            events.create(
                "ml",
                SCORED,
                f"Appointment/{fact['_id']}",
                {
                    "appointmentId": fact["_id"],
                    "patientId": fact["patientId"],
                    "start": iso(fact["startAt"]),
                    "score": result.score,
                    "threshold": result.threshold,
                    "highRisk": result.high_risk,
                    "modelName": MODEL_NAME,
                    "modelVersion": result.model_version,
                    "scoredAt": iso(now),
                },
            ),
        )
        shadow = self.holder.shadow(feats, result)
        if shadow is not None:
            self._save(s, fact, feats, shadow, now, shadow=True)

    def _save(
        self, s: ClientSession, fact: dict[str, Any], feats: dict[str, Any], r: Scored, now: datetime, shadow: bool
    ) -> None:
        self.db.predictions.replace_one(
            {"appointmentId": fact["_id"], "shadow": shadow, "modelVersion": r.model_version},
            {
                "appointmentId": fact["_id"],
                "patientId": fact["patientId"],
                "modelName": MODEL_NAME,
                "modelVersion": r.model_version,
                "score": r.score,
                "threshold": r.threshold,
                "highRisk": r.high_risk,
                "features": feats,  # AC-15.2: store the features that were used
                "predictedAt": now,
                "latencyMs": r.latency_ms,
                "shadow": shadow,
                "startAt": fact["startAt"],
            },
            upsert=True,
            session=s,
        )


def labeled_since(db: Database[Doc], since: datetime | None) -> int:
    q: dict[str, Any] = {"outcome": {"$in": ["fulfilled", "noshow"]}}
    if since is not None:
        q["outcomeAt"] = {"$gte": since}
    return db.appointment_facts.count_documents(q)


def recent_window(days: int) -> datetime:
    return datetime.now(UTC) - timedelta(days=days)
