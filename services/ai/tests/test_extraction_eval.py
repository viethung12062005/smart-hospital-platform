"""AI-27/AI-28 (US-061, NFR-AI4): labelled synthetic extraction set and its field/classification evaluation."""

from collections import Counter
from pathlib import Path

from shp_ai.eval import extraction_dataset as ds
from shp_ai.eval import extraction_eval as ev
from shp_ai.extraction.validator import REQUIRED_FIELDS

DATASET = Path(__file__).parent / "data" / "extraction-dataset.v1.json"


def test_dataset_file_is_in_sync_with_the_generator() -> None:
    assert DATASET.read_text(encoding="utf-8") == ds.to_json(ds.generate())


def test_dataset_has_at_least_60_labelled_documents_of_all_three_types() -> None:
    docs = ds.load(DATASET)
    assert len(docs) >= 60
    assert len({d.id for d in docs}) == len(docs)
    types = Counter(d.docType for d in docs)
    assert set(types) == {"lab_result", "prescription", "referral"}
    assert all(n >= 15 for n in types.values())
    for d in docs:
        assert d.loincCode == ds.LOINC_BY_TYPE[d.docType]
        assert d.ocrText.strip() and "giả lập" in d.ocrText  # synthetic marker, fake names only
        assert d.expectedFields
        for f in d.expectedFields:
            assert f.name and f.value is not None and isinstance(f.required, bool)
        names = {f.name for f in d.expectedFields if f.required}
        assert set(REQUIRED_FIELDS[ds.LOINC_BY_TYPE[d.docType]]) <= names
    edges = Counter(e for d in docs for e in d.edgeCases)
    for tag in ("abnormal-values", "missing-optional", "unit-variant", "ocr-noise", "decimal-comma", "bilingual"):
        assert edges[tag] > 0, tag


def test_field_matching_normalizes_value_and_unit() -> None:
    gold = {"name": "creatinine", "value": 120.0, "unit": "umol/L"}
    assert ev.field_matches({"name": "creatinine", "value": 120, "unit": "µmol/L"}, gold)
    assert not ev.field_matches({"name": "creatinine", "value": 121, "unit": "umol/L"}, gold)
    assert not ev.field_matches({"name": "creatinine", "value": 120, "unit": "mg/dL"}, gold)
    assert ev.field_matches(
        {"name": "frequency", "value": "2  LẦN/ngày", "unit": None},
        {**gold, "name": "frequency", "value": "2 lần/ngày", "unit": None},
    )


def test_classification_and_field_f1_meet_nfr_ai4() -> None:
    result = ev.run(ev.deterministic_router(), ds.load(DATASET))
    m = result["metrics"]
    assert m["documents"] >= 60
    assert m["classification"]["macroF1"] >= 0.85
    assert m["classification"]["accuracy"] >= 0.85
    assert m["fields"]["f1"] >= 0.85
    assert m["fields"]["precision"] >= 0.85 and m["fields"]["recall"] >= 0.85
    assert all(result["passed"].values())
    assert m["suggestedAccept"]["threshold"] == 0.85
    assert m["latencyMs"]["p95"] >= m["latencyMs"]["p50"] >= 0.0
    # garbled OCR lines are real misses, not silently dropped from the gold labels
    assert m["failures"]


def test_report_contains_all_tables(tmp_path: Path) -> None:
    docs = ds.load(DATASET)
    md = ev.report_markdown({ev.DETERMINISTIC: ev.run(ev.deterministic_router(), docs)}, docs)
    for heading in (
        "## Summary",
        "Classification per docType",
        "Fields per name",
        "suggestedAccept",
        "Latency",
        "NFR-AI4",
    ):
        assert heading in md
    assert "**PASS**" in md
