"""Field-level and classification evaluation of document extraction (AI-28; US-061, NFR-AI4).

Runs every document of the labelled SYNTHETIC set (`tests/data/extraction-dataset.v1.json`, AI-27) through the real
extraction pipeline (`extract_document`: prompt build, router, JSON parsing, `ExtractionValidator` plausibility rules,
confidence aggregation and `suggestedAccept`) and scores the output against the gold labels.

Metrics:
- Classification: accuracy and Macro-F1 over the three docTypes, plus per-docType precision/recall/F1.
- Fields: micro precision/recall/F1 overall, per docType and per field name. A predicted field is a true positive when
  its name matches a gold field and its value (numbers within 1e-6, text case/whitespace-insensitive) and canonical
  unit match too.
- `suggestedAccept` at the 0.85 threshold: precision/recall against "the document was extracted fully correctly".
- Latency per document (p50, p95, max in ms).

NFR-AI4 passes when classification Macro-F1 >= 0.85 and field-level F1 >= 0.85.

  python -m shp_ai.eval.extraction_eval --out docs/05-qa/ai-extraction-eval-report.md          # deterministic (CI)
  python -m shp_ai.eval.extraction_eval --out docs/05-qa/ai-extraction-eval-report.md --live   # + each real model
"""

import argparse
import json
import math
import re
import statistics
import time
import unicodedata
from collections.abc import Sequence
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import shp_ai.main  # noqa: F401 - initialise the app modules first (shp_ai.extraction imports wiring lazily)
from shp_ai.eval.extraction_dataset import (
    DEFAULT_PATH,
    LAB_RESULT,
    LAB_TESTS,
    LOINC_BY_TYPE,
    PRESCRIPTION,
    REFERRAL,
    LabelledDocument,
    load,
)
from shp_ai.extraction.extractor import TASK, extract_document
from shp_ai.extraction.jobs import SUGGEST_ACCEPT_THRESHOLD
from shp_ai.extraction.validator import DOC_TYPE_TO_CATEGORY
from shp_ai.llm_config import DEFAULT
from shp_platform.llm import ChainStep, ChatMessage, FakeProvider, Provider, Router, TaskConfig

THRESHOLD = 0.85
DOC_TYPES = (LAB_RESULT, PRESCRIPTION, REFERRAL)
DETERMINISTIC = "deterministic rules (offline, CI)"

# ---------------------------------------------------------------------------
# Deterministic rule-based "model" (offline mode): reads the prompt's <document>, answers in the LLM JSON contract
# ---------------------------------------------------------------------------

_NUM = r"([0-9]+(?:[.,][0-9]+)?)"
_SEP = r"\s*[:.=\t]*\s*"
_UNIT_ALIASES = {"G/L": "10^9/L"}


def _fold(text: str) -> str:
    """Lower-case and strip Vietnamese diacritics (đ -> d) so headers without diacritics still match."""
    norm = unicodedata.normalize("NFD", text.replace("đ", "d").replace("Đ", "D"))
    return "".join(c for c in norm if unicodedata.category(c) != "Mn").lower()


def _classify(text: str) -> tuple[str | None, float]:
    t = _fold(text)
    if "don thuoc" in t or "prescription" in t:
        return LOINC_BY_TYPE[PRESCRIPTION], 0.97
    if "chuyen tuyen" in t or "referral" in t:
        return LOINC_BY_TYPE[REFERRAL], 0.97
    if "xet nghiem" in t or "lab result" in t:
        return LOINC_BY_TYPE[LAB_RESULT], 0.96
    return None, 0.0


def _confidence(line: str) -> float:
    noisy = "~" in line or ".." in line or "\t" in line or " :" in line
    return 0.9 if noisy else 0.96


def _lab_patterns() -> list[tuple[str, re.Pattern[str]]]:
    pats: list[tuple[str, str]] = [(label, name) for name, spec in LAB_TESTS.items() for label in spec[0]]
    pats.sort(key=lambda p: -len(p[0]))  # longest label first ("Hemoglobin A1c" before "Hemoglobin")
    return [(name, re.compile(rf"^\s*{re.escape(label)}{_SEP}{_NUM}\s*(\S+)", re.IGNORECASE)) for label, name in pats]


_LAB_PATTERNS = _lab_patterns()
_BP = re.compile(rf"^\s*Huyết áp{_SEP}(\d+)\s*/\s*(\d+)\s*mmHg", re.IGNORECASE)


def _text_field(line: str, labels: str) -> str | None:
    m = re.match(rf"^\s*(?:{labels}){_SEP}(.+?)\s*~?\s*$", line, re.IGNORECASE)
    return m.group(1).strip() if m else None


def _rule_fields(doc_type: str, text: str) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []

    def add(name: str, value: Any, unit: str | None, line: str) -> None:
        out.append({"name": name, "value": value, "unit": unit, "confidence": _confidence(line), "page": 1})

    for line in text.splitlines():
        if doc_type == LOINC_BY_TYPE[LAB_RESULT]:
            bp = _BP.match(line)
            if bp:
                add("blood_pressure", f"{bp.group(1)}/{bp.group(2)}", "mmHg", line)
                continue
            for name, pat in _LAB_PATTERNS:
                m = pat.match(line)
                if m:
                    unit = _UNIT_ALIASES.get(m.group(2), m.group(2))
                    add(name, float(m.group(1).replace(",", ".")), unit, line)
                    break
        elif doc_type == LOINC_BY_TYPE[PRESCRIPTION]:
            if (v := _text_field(line, "Tên thuốc|Drug")) is not None:
                add("medication_name", v, None, line)
            elif (v := _text_field(line, "Liều dùng|Dose")) is not None:
                m = re.match(rf"{_NUM}\s*(\S+)", v)
                if m:
                    add("dosage", float(m.group(1).replace(",", ".")), m.group(2), line)
            elif (v := _text_field(line, "Số lần|Frequency")) is not None:
                add("frequency", v, None, line)
            elif (v := _text_field(line, "Thời gian dùng|Duration")) is not None:
                add("duration", v, None, line)
        elif doc_type == LOINC_BY_TYPE[REFERRAL]:
            if (v := _text_field(line, "Chuyên khoa|Specialty")) is not None:
                add("specialty", v, None, line)
            elif (v := _text_field(line, "Lý do chuyển|Reason")) is not None:
                add("reason", v, None, line)
            elif (v := _text_field(line, "Mức độ|Urgency")) is not None:
                urgency = {"thuong quy": "routine", "khan": "urgent", "cap cuu": "emergency"}.get(_fold(v), v.lower())
                add("urgency", urgency, None, line)
    return out


def rule_reply(msgs: Sequence[ChatMessage]) -> str:
    content = msgs[-1].content
    m = re.search(r"<document>\n?(.*?)\n?</document>", content, re.DOTALL)
    text = m.group(1) if m else content
    doc_type, conf = _classify(text)
    if doc_type is None:
        return json.dumps({"classification": {"docType": "unknown", "confidence": 0.0}, "fields": []})
    return json.dumps(
        {"classification": {"docType": doc_type, "confidence": conf}, "fields": _rule_fields(doc_type, text)},
        ensure_ascii=False,
    )


def deterministic_router() -> Router:
    return Router(
        [FakeProvider("rules", external=False, reply=rule_reply)],
        {TASK: TaskConfig([ChainStep("rules", "rules", False)], "human-review")},
    )


def single_model_router(provider: Provider, model: str) -> Router:
    return Router([provider], {TASK: TaskConfig([ChainStep(provider.name, model)], "human-review")})


# ---------------------------------------------------------------------------
# Scoring
# ---------------------------------------------------------------------------


@dataclass
class Counts:
    tp: int = 0
    fp: int = 0
    fn: int = 0

    def add(self, other: "Counts") -> None:
        self.tp += other.tp
        self.fp += other.fp
        self.fn += other.fn

    def prf(self) -> dict[str, float]:
        p = self.tp / (self.tp + self.fp) if self.tp + self.fp else 0.0
        r = self.tp / (self.tp + self.fn) if self.tp + self.fn else 0.0
        f1 = 2 * p * r / (p + r) if p + r else 0.0
        return {"precision": round(p, 4), "recall": round(r, 4), "f1": round(f1, 4)}


@dataclass
class DocResult:
    id: str
    gold_type: str
    predicted_type: str | None
    counts: Counts
    per_field: dict[str, Counts]
    suggested_accept: bool
    fully_correct: bool
    latency_ms: float
    errors: list[str] = field(default_factory=list)


_CANON_UNITS = {
    "mmol/l": "mmol/L",
    "mg/dl": "mg/dL",
    "g/dl": "g/dL",
    "g/l": "g/L",
    "mmhg": "mmHg",
    "umol/l": "umol/L",
    "µmol/l": "umol/L",
    "μmol/l": "umol/L",
    "10^9/l": "10^9/L",
    "meq/l": "mEq/L",
}


def _unit(u: Any) -> str | None:
    if not isinstance(u, str) or not u.strip():
        return None
    s = u.strip()
    return _CANON_UNITS.get(s.lower(), s.lower())


def _value_eq(a: Any, b: Any) -> bool:
    if (
        isinstance(a, (int, float))
        and not isinstance(a, bool)
        and isinstance(b, (int, float))
        and not isinstance(b, bool)
    ):
        return math.isclose(float(a), float(b), abs_tol=1e-6)
    return " ".join(str(a).split()).casefold() == " ".join(str(b).split()).casefold()


def field_matches(pred: dict[str, Any], gold: dict[str, Any]) -> bool:
    return (
        str(pred.get("name", "")).lower() == str(gold["name"]).lower()
        and _value_eq(pred.get("value"), gold["value"])
        and _unit(pred.get("unit")) == _unit(gold.get("unit"))
    )


def score_fields(predicted: list[dict[str, Any]], expected: list[dict[str, Any]]) -> tuple[Counts, dict[str, Counts]]:
    total = Counts()
    per: dict[str, Counts] = {}
    unmatched = list(expected)
    for p in predicted:
        name = str(p.get("name", ""))
        hit = next((g for g in unmatched if field_matches(p, g)), None)
        c = per.setdefault(name, Counts())
        if hit is not None:
            unmatched.remove(hit)
            c.tp += 1
            total.tp += 1
        else:
            c.fp += 1
            total.fp += 1
    for g in unmatched:
        per.setdefault(str(g["name"]), Counts()).fn += 1
        total.fn += 1
    return total, per


def evaluate_document(router: Router, doc: LabelledDocument) -> DocResult:
    start = time.perf_counter()
    out = extract_document(router, doc.ocrText)
    latency = (time.perf_counter() - start) * 1000.0
    predicted_type = DOC_TYPE_TO_CATEGORY.get(out.classification["docType"]) if out.classification else None
    expected = [f.to_dict() for f in doc.expectedFields]
    counts, per = score_fields(out.fields, expected)
    return DocResult(
        id=doc.id,
        gold_type=doc.docType,
        predicted_type=predicted_type,
        counts=counts,
        per_field=per,
        suggested_accept=out.suggested_accept,
        fully_correct=predicted_type == doc.docType and counts.fp == 0 and counts.fn == 0,
        latency_ms=latency,
        errors=list(out.validation_errors),
    )


def _percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    k = max(0, min(len(ordered) - 1, math.ceil(pct / 100.0 * len(ordered)) - 1))
    return ordered[k]


def run(router: Router, docs: list[LabelledDocument]) -> dict[str, Any]:
    results = [evaluate_document(router, d) for d in docs]

    per_type_cls: dict[str, Counts] = {t: Counts() for t in DOC_TYPES}
    for r in results:
        if r.predicted_type == r.gold_type:
            per_type_cls[r.gold_type].tp += 1
        else:
            per_type_cls[r.gold_type].fn += 1
            if r.predicted_type in per_type_cls:
                per_type_cls[r.predicted_type].fp += 1
    cls_per_type = {
        t: c.prf() | {"support": sum(1 for r in results if r.gold_type == t)} for t, c in per_type_cls.items()
    }
    accuracy = sum(1 for r in results if r.predicted_type == r.gold_type) / len(results) if results else 0.0
    macro_f1 = statistics.fmean(v["f1"] for v in cls_per_type.values())

    overall = Counts()
    by_type: dict[str, Counts] = {t: Counts() for t in DOC_TYPES}
    by_field: dict[str, Counts] = {}
    for r in results:
        overall.add(r.counts)
        by_type[r.gold_type].add(r.counts)
        for name, c in r.per_field.items():
            by_field.setdefault(name, Counts()).add(c)

    accept = Counts()
    for r in results:
        if r.suggested_accept and r.fully_correct:
            accept.tp += 1
        elif r.suggested_accept:
            accept.fp += 1
        elif r.fully_correct:
            accept.fn += 1

    latencies = [r.latency_ms for r in results]
    field_prf = overall.prf()
    metrics: dict[str, Any] = {
        "documents": len(results),
        "classification": {"accuracy": round(accuracy, 4), "macroF1": round(macro_f1, 4), "perType": cls_per_type},
        "fields": overall.prf() | {"tp": overall.tp, "fp": overall.fp, "fn": overall.fn},
        "fieldsPerType": {t: c.prf() for t, c in by_type.items()},
        "fieldsPerName": {
            n: c.prf() | {"support": c.tp + c.fn} for n, c in sorted(by_field.items(), key=lambda kv: kv[0])
        },
        "suggestedAccept": accept.prf()
        | {
            "threshold": SUGGEST_ACCEPT_THRESHOLD,
            "accepted": sum(1 for r in results if r.suggested_accept),
            "fullyCorrect": sum(1 for r in results if r.fully_correct),
        },
        "latencyMs": {
            "p50": round(_percentile(latencies, 50), 2),
            "p95": round(_percentile(latencies, 95), 2),
            "max": round(max(latencies, default=0.0), 2),
        },
        "failures": [
            {
                "id": r.id,
                "goldType": r.gold_type,
                "predictedType": r.predicted_type,
                "fp": r.counts.fp,
                "fn": r.counts.fn,
            }
            for r in results
            if not r.fully_correct
        ],
    }
    passed = {
        "classificationMacroF1": round(macro_f1, 4) >= THRESHOLD,
        "fieldF1": field_prf["f1"] >= THRESHOLD,
    }
    return {"metrics": metrics, "passed": passed}


# ---------------------------------------------------------------------------
# Report
# ---------------------------------------------------------------------------


def _pct(v: float) -> str:
    return f"{v * 100:.1f}%"


def report_markdown(results: dict[str, dict[str, Any]], docs: list[LabelledDocument]) -> str:
    type_counts = {t: sum(1 for d in docs if d.docType == t) for t in DOC_TYPES}
    edge_counts: dict[str, int] = {}
    for d in docs:
        for e in d.edgeCases:
            edge_counts[e] = edge_counts.get(e, 0) + 1
    lines = [
        "# AI document extraction evaluation report (NFR-AI4)",
        "",
        "Generated by `python -m shp_ai.eval.extraction_eval` (AI-28, US-061). Do not edit by hand.",
        "",
        "## Dataset",
        "",
        f"- `services/ai/tests/data/extraction-dataset.v1.json` (AI-27): **{len(docs)} SYNTHETIC documents**, "
        "fake names and record numbers only, no real patient data.",
        f"- {type_counts[LAB_RESULT]} `lab_result` (LOINC 11502-2), {type_counts[PRESCRIPTION]} `prescription` "
        f"(57833-6), {type_counts[REFERRAL]} `referral` (57133-1); "
        f"{sum(len(d.expectedFields) for d in docs)} gold fields.",
        "- Edge cases: " + ", ".join(f"{k} ({v})" for k, v in sorted(edge_counts.items())) + ".",
        "",
        "## Method",
        "",
        "Each document's OCR text runs through the production `extract_document` pipeline (prompt, LLM router, JSON "
        "parsing, `ExtractionValidator` plausibility rules, `overallConfidence = min(required)`, `suggestedAccept` at "
        f"{SUGGEST_ACCEPT_THRESHOLD}). A predicted field is correct when name, normalized value and canonical unit all "
        "match the gold label.",
        "",
        "> **Execution mode:** This baseline report was executed in **offline deterministic mode** (using a rule-based "
        "reader in place of live LLM calls to validate schema, normalization, unit/value plausibility, and confidence "
        "gating in CI without network access). Running with `--live` evaluates live DeepSeek and Gemini providers once "
        "API keys are configured.",
        "",
        "## Summary",
        "",
        "| Model | Docs | Classification accuracy | Classification Macro-F1 | Field precision | Field recall | "
        "Field F1 | Latency p50 (ms) | Latency p95 (ms) | NFR-AI4 (≥ 0.85) |",
        "|---|---|---|---|---|---|---|---|---|---|",
    ]
    for name, r in results.items():
        m = r["metrics"]
        ok = all(r["passed"].values())
        lines.append(
            f"| {name} | {m['documents']} | {m['classification']['accuracy']:.4f} | "
            f"{m['classification']['macroF1']:.4f} | {m['fields']['precision']:.4f} | {m['fields']['recall']:.4f} | "
            f"{m['fields']['f1']:.4f} | {m['latencyMs']['p50']} | {m['latencyMs']['p95']} | "
            f"{'**PASS**' if ok else '**FAIL**'} |"
        )
    for name, r in results.items():
        m = r["metrics"]
        lines += [
            "",
            f"## Details: {name}",
            "",
            "### Classification per docType",
            "",
            "| docType | Support | Precision | Recall | F1 |",
            "|---|---|---|---|---|",
        ]
        for t, v in m["classification"]["perType"].items():
            lines.append(f"| `{t}` | {v['support']} | {v['precision']:.4f} | {v['recall']:.4f} | {v['f1']:.4f} |")
        lines += ["", "### Fields per docType", "", "| docType | Precision | Recall | F1 |", "|---|---|---|---|"]
        for t, v in m["fieldsPerType"].items():
            lines.append(f"| `{t}` | {v['precision']:.4f} | {v['recall']:.4f} | {v['f1']:.4f} |")
        lines += [
            "",
            "### Fields per name",
            "",
            "| Field | Support | Precision | Recall | F1 |",
            "|---|---|---|---|---|",
        ]
        for n, v in m["fieldsPerName"].items():
            lines.append(f"| `{n}` | {v['support']} | {v['precision']:.4f} | {v['recall']:.4f} | {v['f1']:.4f} |")
        sa = m["suggestedAccept"]
        lat = m["latencyMs"]
        lines += [
            "",
            f"### `suggestedAccept` at {sa['threshold']}",
            "",
            "| Accepted | Fully correct | Precision | Recall | F1 |",
            "|---|---|---|---|---|",
            f"| {sa['accepted']} | {sa['fullyCorrect']} | {sa['precision']:.4f} | {sa['recall']:.4f} | "
            f"{sa['f1']:.4f} |",
            "",
            "### Latency per document",
            "",
            "| p50 (ms) | p95 (ms) | max (ms) |",
            "|---|---|---|",
            f"| {lat['p50']} | {lat['p95']} | {lat['max']} |",
            "",
            "### NFR-AI4 gates",
            "",
            "| Gate | Value | Threshold | Result |",
            "|---|---|---|---|",
            f"| Classification Macro-F1 | {m['classification']['macroF1']:.4f} | ≥ {THRESHOLD} | "
            f"{'PASS' if r['passed']['classificationMacroF1'] else 'FAIL'} |",
            f"| Field-level F1 | {m['fields']['f1']:.4f} | ≥ {THRESHOLD} | "
            f"{'PASS' if r['passed']['fieldF1'] else 'FAIL'} |",
        ]
        if m["failures"]:
            lines += [
                "",
                "### Documents not extracted fully correctly",
                "",
                "| Document | Gold docType | Predicted docType | False positives | Missed fields |",
                "|---|---|---|---|---|",
            ]
            for f in m["failures"]:
                lines.append(f"| {f['id']} | `{f['goldType']}` | `{f['predictedType']}` | {f['fp']} | {f['fn']} |")
    lines += [
        "",
        "Latency of the deterministic run measures the pipeline without network calls; the `--live` rows include the "
        "provider round trip.",
    ]
    return "\n".join(lines) + "\n"


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", type=Path, required=True, help="Markdown report path")
    ap.add_argument("--dataset", type=Path, default=DEFAULT_PATH)
    ap.add_argument("--json", type=Path, help="also write the raw metrics as JSON")
    ap.add_argument("--live", action="store_true", help="also evaluate each real model in the extraction chain")
    a = ap.parse_args()
    docs = load(a.dataset)
    results: dict[str, dict[str, Any]] = {DETERMINISTIC: run(deterministic_router(), docs)}
    if a.live:
        from shp_ai.llm_config import providers_from
        from shp_ai.settings import Settings

        for p in providers_from(Settings()):
            model = next((s["model"] for s in DEFAULT["tasks"][TASK]["chain"] if s["provider"] == p.name), None)
            if model is not None:
                results[f"{p.name}/{model}"] = run(single_model_router(p, model), docs)
    md = report_markdown(results, docs)
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(md, encoding="utf-8")
    if a.json:
        a.json.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(md)


if __name__ == "__main__":
    main()
