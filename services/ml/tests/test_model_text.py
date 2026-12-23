"""Crafted model texts never reach the native LightGBM parser (CVE-2026-92786, GHSA-fhjh-xqqj-cjf5)."""

import hashlib
import json
import re
import sys
import traceback
from collections.abc import Callable
from contextlib import nullcontext
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock

import lightgbm as lgb
import numpy as np
import pandas as pd
import pytest

from shp_ml import synth
from shp_ml.features import CATEGORICAL, FEATURES, training_frame
from shp_ml.model import NoShowModel
from shp_ml.model_text import InvalidModelTextError, validate_model_text
from shp_ml.pipeline import PARAM_GRID, _params
from shp_ml.registry import FileRegistry, MlflowRegistry
from shp_ml.serving import ModelHolder


def _train(frame: pd.DataFrame, rounds: int = 5, **params: Any) -> lgb.Booster:
    data = lgb.Dataset(frame[FEATURES], frame["label"])
    return lgb.train({**_params(PARAM_GRID[0], 1), **params}, data, num_boost_round=rounds)


@pytest.fixture(scope="module")
def frame() -> pd.DataFrame:
    return training_frame(synth.generate(rows=3000, patients=1500, seed=1))


@pytest.fixture(scope="module")
def booster(frame: pd.DataFrame) -> lgb.Booster:
    return _train(frame)


@pytest.fixture(scope="module")
def text(booster: lgb.Booster) -> str:
    return str(booster.model_to_string())


def _resize(text: str) -> str:
    """Recompute tree_sizes, so that a crafted text fails on the crafted field and not on the sizes."""
    start = text.index("\nTree=") + 1
    blocks = re.split(r"(?=^Tree=)", text[start : text.index("end of trees\n")], flags=re.M)[1:]
    sizes = " ".join(str(len(b)) for b in blocks)
    return re.sub(r"^tree_sizes=.*$", f"tree_sizes={sizes}", text, count=1, flags=re.M)


def _set(key: str, change: Callable[[list[str]], list[str]]) -> Callable[[str], str]:
    """Change the values of the first line with this key."""

    def edit(text: str) -> str:
        line = re.search(rf"^{key}=(.*)$", text, flags=re.M)
        assert line is not None
        return _resize(text[: line.start(1)] + " ".join(change(line[1].split(" "))) + text[line.end(1) :])

    return edit


def _first(value: str) -> Callable[[list[str]], list[str]]:
    return lambda items: [value, *items[1:]]


def _parameters(line: str) -> Callable[[str], str]:
    """Add this text as the first line of the parameter section."""
    return lambda text: text.replace("\nparameters:\n", f"\nparameters:\n{line}\n", 1)


def _heading(new: str) -> Callable[[str], str]:
    """Replace the heading of the parameter section."""
    return lambda text: text.replace("\nparameters:\n", f"\n{new}\n", 1)


def _tail_end(new: str) -> Callable[[str], str]:
    """Replace the line that ends the parameter section."""
    return lambda text: text.replace("\nend of parameters\n", f"\n{new}\n", 1)


def _pandas_categorical(value: str) -> Callable[[str], str]:
    """Replace the payload of the pandas_categorical line."""
    return lambda text: re.sub(r"^pandas_categorical:.*$", f"pandas_categorical:{value}", text, count=1, flags=re.M)


def _categorical_threshold(value: str) -> Callable[[str], str]:
    """Replace the threshold of the first categorical node with `value`."""

    def edit(text: str) -> str:
        decision_match = re.search(r"^decision_type=(.*)$", text, flags=re.M)
        assert decision_match is not None
        decisions = [int(x) for x in decision_match[1].split(" ")]
        cat_idx = next(i for i, d in enumerate(decisions) if d & 1)
        threshold_match = re.search(r"^threshold=(.*)$", text, flags=re.M)
        assert threshold_match is not None
        items = threshold_match[1].split(" ")
        items[cat_idx] = value
        return _resize(text[: threshold_match.start(1)] + " ".join(items) + text[threshold_match.end(1) :])

    return edit


CRAFTED: dict[str, tuple[Callable[[str], str], str]] = {
    "node index too large": (_set("left_child", _first("999999")), "child index outside"),
    "leaf index too large": (_set("right_child", _first("-999999")), "child index outside"),
    "cycle to the root": (_set("left_child", _first("0")), "more than once"),
    "shared child": (_set("left_child", lambda v: [v[1], *v[1:]]), "more than once"),
    "child not a number": (_set("left_child", _first("1x")), "not a list of integers"),
    "short child list": (_set("right_child", lambda v: v[:-1]), "right_child has"),
    "split_feature too large": (_set("split_feature", _first(str(len(FEATURES)))), "split_feature outside"),
    "split_feature negative": (_set("split_feature", _first("-1")), "split_feature outside"),
    "split_gain not a number": (_set("split_gain", _first("abc")), "split_gain is not"),
    "split_gain inf": (_set("split_gain", _first("inf")), "split_gain is not"),
    "threshold nan": (_set("threshold", _first("nan")), "threshold is not"),
    "threshold -inf": (_set("threshold", _first("-inf")), "threshold is not"),
    "threshold +inf": (_set("threshold", _first("+inf")), "threshold is not"),
    "threshold 1e999": (_set("threshold", _first("1e999")), "threshold is not"),
    "threshold inf on categorical node": (_categorical_threshold("inf"), "categorical nodes do not match"),
    "leaf_value overflow": (_set("leaf_value", _first("1e999")), "leaf_value is not"),
    "too many leaves declared": (_set("num_leaves", _first("16")), "values, expected 15"),
    "huge num_leaves": (_set("num_leaves", _first("2000000000")), "num_leaves outside"),
    "zero num_leaves": (_set("num_leaves", _first("0")), "num_leaves outside"),
    "num_cat mismatch": (_set("num_cat", _first("1")), "categorical nodes do not match"),
    "num_cat zero with sets": (_set("num_cat", _first("0")), "unexpected or missing field"),
    "unknown decision_type": (_set("decision_type", _first("12")), "unknown decision_type"),
    "cat_boundaries not from 0": (_set("cat_boundaries", _first("1")), "cat_boundaries is not"),
    "cat_boundaries past the end": (_set("cat_boundaries", lambda v: [*v[:-1], "9999"]), "cat_threshold has"),
    "cat_threshold negative": (_set("cat_threshold", _first("-1")), "cat_threshold outside"),
    "linear tree": (_set("is_linear", _first("1")), "linear trees"),
    "repeated field": (lambda t: _resize(t.replace("\nshrinkage=", "\nnum_leaves=15\nshrinkage=", 1)), "repeated"),
    "unknown field": (lambda t: _resize(t.replace("\nshrinkage=", "\nleaf_coeff=1\nshrinkage=", 1)), "unexpected"),
    "missing field": (lambda t: _resize(re.sub(r"\nleft_child=.*", "", t, count=1)), "missing field"),
    "wrong tree_sizes": (lambda t: re.sub(r"tree_sizes=\d+", "tree_sizes=10", t, count=1), "tree"),
    "tree_sizes past the end": (lambda t: re.sub(r"tree_sizes=\d+", "tree_sizes=99999999", t, count=1), "tree_sizes"),
    "tree missing in tree_sizes": (lambda t: re.sub(r"(tree_sizes=.*) \d+", r"\1", t, count=1), "tree_sizes"),
    "two classes": (lambda t: t.replace("num_class=1", "num_class=2", 1), "num_class"),
    "more features": (lambda t: t.replace("max_feature_idx=11", "max_feature_idx=99", 1), "max_feature_idx"),
    "carriage return": (lambda t: t.replace("\nTree=0\n", "\nTree=0\r\n", 1), "unexpected characters"),
    "no end marker": (lambda t: t.replace("end of trees\n", "", 1), "no end of trees"),
    "empty": (lambda _: "", "no end of trees"),
    # The next three crash LightGBM 4.7.0 (SIGSEGV) or make it fail with a string or memory error.
    "parameter without a name": (_parameters("["), "parameters: malformed line"),
    "parameter not in brackets": (_parameters("zzz"), "parameters: malformed line"),
    "parameter without a value": (_parameters("[verbosity:"), "parameters: malformed line"),
    "parameter breaks the JSON": (_parameters('[data: a", "x": "y]'), "parameters: malformed line"),
    "parameter with a backslash": (_parameters("[data: a\\]"), "parameters: malformed line"),
    "parameter with a tab": (_parameters("[data: a\tb]"), "parameters: malformed line"),
    "second parameters inside": (_parameters("parameters:\n["), "parameters: malformed line"),
    "parameters right after the trees": (
        lambda t: t.replace("end of trees\n", "end of trees\nparameters:\n[\n", 1),
        "parameters: malformed line",
    ),
    "parameters after the end": (_tail_end("end of parameters\nparameters:\n["), "parameters: unexpected line"),
    "end before the parameters": (_heading("end of parameters\nparameters:\n["), "parameters: unexpected line"),
    "prefix before parameters": (_heading("xparameters:\n["), "parameters: unexpected line"),
    "space before parameters": (_heading(" parameters:\n["), "parameters: unexpected line"),
    "space after parameters": (_heading("parameters: \n["), "parameters: unexpected line"),
    "capital in parameters": (_heading("Parameters:\n["), "parameters: unexpected line"),
    "unicode line break": (_heading("x\x85parameters:\n["), "parameters: unexpected line"),
    "carriage return in parameters": (_heading("x\rparameters:\r["), "parameters: unexpected characters"),
    "zero byte in parameters": (_parameters("[data: \0]"), "unexpected characters"),
    "no end of parameters": (_tail_end(""), "parameters: malformed line"),
    "space after the end": (_tail_end("end of parameters "), "parameters: malformed line"),
    "cut inside the parameters": (lambda t: t[: t.index("[verbosity: ")], "parameters: no end"),
    "text after pandas_categorical": (lambda t: t + "parameters:\n[\n", "parameters: unexpected line"),
    "extra newline after pandas_categorical": (lambda t: t + "\n", "parameters: unexpected line"),
    "many blank lines after pandas_categorical": (lambda t: t + "\n" * 20, "parameters: unexpected line"),
    "missing newline after pandas_categorical": (lambda t: t.rstrip("\n"), "parameters: unexpected line"),
    "trailing space on pandas_categorical line": (lambda t: t[:-1] + " \n", "invalid pandas_categorical"),
    "trailing tab on pandas_categorical line": (lambda t: t[:-1] + "\t\n", "invalid pandas_categorical"),
    "leading space on pandas_categorical value": (
        lambda t: t.replace("pandas_categorical:", "pandas_categorical: ", 1),
        "invalid pandas_categorical",
    ),
    "spaces after pandas_categorical line": (lambda t: t + " \n", "parameters: unexpected line"),
    "spaces without newline after pandas_categorical": (lambda t: t + "   ", "parameters: unexpected line"),
    "crlf on pandas_categorical line": (lambda t: t[:-1] + "\r\n", "parameters: unexpected characters"),
    "crlf after pandas_categorical line": (lambda t: t + "\r\n", "parameters: unexpected characters"),
    "pandas_categorical number": (_pandas_categorical("123"), "invalid pandas_categorical"),
    "pandas_categorical short list": (_pandas_categorical('[["a"]]'), "invalid pandas_categorical"),
    "pandas_categorical invalid json": (_pandas_categorical("{bad"), "invalid pandas_categorical"),
    "pandas_categorical null": (_pandas_categorical("null"), "invalid pandas_categorical"),
    "pandas_categorical empty list": (_pandas_categorical("[]"), "invalid pandas_categorical"),
    "pandas_categorical non-scalar": (
        _pandas_categorical('[[{}], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical null element": (
        _pandas_categorical('[[null], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical duplicate string": (
        _pandas_categorical('[["a", "a"], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical duplicate int and bool": (
        _pandas_categorical('[[1, true], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical duplicate zero and false": (
        _pandas_categorical('[[0, false], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical duplicate int and float": (
        _pandas_categorical('[[1, 1.0], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical duplicate float64 collision": (
        _pandas_categorical('[[9007199254740993, 9007199254740992.0], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical empty column": (
        _pandas_categorical('[[], ["1"], ["2"], ["3"], ["4"]]'),
        "invalid pandas_categorical",
    ),
    "pandas_categorical all empty columns": (_pandas_categorical("[[], [], [], [], []]"), "invalid pandas_categorical"),
    "missing pandas_categorical": (
        lambda t: re.sub(r"\npandas_categorical:.*\n?", "\n", t, count=1),
        "missing pandas_categorical",
    ),
    "pandas_categorical before parameters": (
        _heading('pandas_categorical:[["a"],["b"],["c"],["d"],["e"]]\nparameters:'),
        "parameters: unexpected line",
    ),
}


def test_real_model_is_accepted_and_scores_the_same(frame: pd.DataFrame, booster: lgb.Booster, text: str) -> None:
    assert "\ncat_threshold=" in text  # the sample covers categorical splits
    model = NoShowModel.from_text(text, "1", 0.5)
    np.testing.assert_array_equal(model.predict_frame(frame), booster.predict(frame[FEATURES]))
    validate_model_text(model.to_text(), FEATURES)  # a loaded model written again is still accepted


def test_real_model_round_trips_preserve_categories_and_predictions(
    tmp_path: Path, frame: pd.DataFrame, booster: lgb.Booster, text: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    expected_predictions = booster.predict(frame[FEATURES])
    expected_categories = booster.pandas_categorical
    assert expected_categories is not None

    # Direct model_to_string()
    validate_model_text(text, FEATURES)
    assert lgb.basic._load_pandas_categorical(model_str=text) == expected_categories
    direct = NoShowModel.from_text(text, "1", 0.5)
    assert direct.booster.pandas_categorical == expected_categories
    np.testing.assert_array_equal(direct.predict_frame(frame), expected_predictions)

    # Plain file write and read back
    model_file = tmp_path / "direct.txt"
    model_file.write_text(text, encoding="utf-8", newline="\n")
    file_text = model_file.read_text(encoding="utf-8")
    validate_model_text(file_text, FEATURES)
    assert lgb.basic._load_pandas_categorical(file_name=model_file) == expected_categories
    assert lgb.basic._load_pandas_categorical(model_str=file_text) == expected_categories
    from_file = NoShowModel.from_text(file_text, "1", 0.5)
    assert from_file.booster.pandas_categorical == expected_categories
    np.testing.assert_array_equal(from_file.predict_frame(frame), expected_predictions)

    # FileRegistry round trip
    file_reg = FileRegistry(tmp_path / "file-registry")
    file_version = file_reg.register(text, {"threshold": 0.5}, "card")
    from_file_reg, _ = file_reg.load(file_version)
    assert from_file_reg.booster.pandas_categorical == expected_categories
    np.testing.assert_array_equal(from_file_reg.predict_frame(frame), expected_predictions)

    # MlflowRegistry round trip (local artifact storage emulation matching log_text/load_text)
    mlflow_root = tmp_path / "mlflow-artifacts"
    runs_dir = mlflow_root / "run-1"

    def _artifact_path(uri: str) -> Path:
        prefix = "runs:/run-1/"
        assert uri.startswith(prefix)
        return runs_dir / uri.removeprefix(prefix)

    def _log_text(content: str, artifact_file: str) -> None:
        dest = runs_dir / artifact_file
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(content, encoding="utf-8")

    def _log_dict(payload: dict[str, Any], artifact_file: str) -> None:
        _log_text(json.dumps(payload), artifact_file)

    class _FakeMlflowClient:
        def get_model_version(self, name: str, version: str) -> Any:
            return SimpleNamespace(name=name, version=version, run_id="run-1")

    fake_mlflow = SimpleNamespace(
        set_tracking_uri=lambda _uri: None,
        set_experiment=lambda _exp: None,
        MlflowClient=_FakeMlflowClient,
        start_run=lambda run_id=None: nullcontext(SimpleNamespace(info=SimpleNamespace(run_id=run_id or "run-1"))),
        log_text=_log_text,
        log_dict=_log_dict,
        register_model=lambda _uri, _name: SimpleNamespace(version="1"),
        artifacts=SimpleNamespace(
            load_text=lambda uri: _artifact_path(uri).read_text(encoding="utf-8"),
            load_dict=lambda uri: json.loads(_artifact_path(uri).read_text(encoding="utf-8")),
        ),
    )
    monkeypatch.setitem(sys.modules, "mlflow", fake_mlflow)
    mlflow_reg = MlflowRegistry("http://example.invalid")
    mlflow_version = mlflow_reg.register(text, {"threshold": 0.5}, "card")
    from_mlflow_reg, _ = mlflow_reg.load(mlflow_version)
    assert from_mlflow_reg.booster.pandas_categorical == expected_categories
    np.testing.assert_array_equal(from_mlflow_reg.predict_frame(frame), expected_predictions)


def test_long_pandas_categorical_line_matches_lightgbm_loader(tmp_path: Path, text: str) -> None:
    long_categories: list[list[Any]] = [
        [f"cat-{i:04d}" for i in range(1000)],
        ["1", "2"],
        ["cardiology", "dermatology"],
        ["web", "staff"],
        ["0-9", "10-19"],
    ]
    payload = json.dumps(long_categories)
    assert len(payload) > 10_000
    long_text = _pandas_categorical(payload)(text)

    validate_model_text(long_text, FEATURES)
    assert lgb.basic._load_pandas_categorical(model_str=long_text) == long_categories
    long_file = tmp_path / "long_model.txt"
    long_file.write_text(long_text, encoding="utf-8", newline="\n")
    assert lgb.basic._load_pandas_categorical(file_name=long_file) == long_categories
    loaded = NoShowModel.from_text(long_text, "1", 0.5)
    assert loaded.booster.pandas_categorical == long_categories


def test_single_leaf_and_numeric_only_trees_are_accepted(frame: pd.DataFrame) -> None:
    stump = str(_train(frame, 2, min_data_in_leaf=5000).model_to_string())
    assert "\nnum_leaves=1\n" in stump
    validate_model_text(stump, FEATURES)
    numeric = str(_train(frame, 1, feature_contri=[1.0] * 7 + [0.0] * 5).model_to_string())
    assert "\nnum_cat=0\n" in numeric and "\nnum_leaves=1\n" not in numeric
    validate_model_text(numeric, FEATURES)


def test_parameter_values_that_training_can_write_are_accepted(text: str) -> None:
    for line in ("[monotone_constraints: ]", "[interaction_constraints: [0,1],[2]]", "[data: /tmp/a: b.csv]"):
        validate_model_text(_parameters(line)(text), FEATURES)


def test_real_model_with_inf_threshold_is_accepted_and_scores_the_same(frame: pd.DataFrame) -> None:
    inf_frame = frame.copy()
    inf_frame["lead_time_days"] = np.where(
        inf_frame["label"] == 1,
        np.nan,
        np.where(inf_frame.index % 2 == 0, 0.0, -1.0),
    )
    booster = _train(inf_frame, rounds=3)
    inf_text = str(booster.model_to_string())
    assert any(
        "inf" in line.split("=", 1)[1].split(" ") for line in inf_text.splitlines() if line.startswith("threshold=")
    )

    model = NoShowModel.from_text(inf_text, "1", 0.5)
    np.testing.assert_array_equal(model.predict_frame(inf_frame), booster.predict(inf_frame[FEATURES]))
    np.testing.assert_array_equal(
        model.booster.predict(inf_frame[FEATURES], pred_contrib=True),
        booster.predict(inf_frame[FEATURES], pred_contrib=True),
    )
    validate_model_text(model.to_text(), FEATURES)


def test_pandas_categorical_matching_frame_categories_is_accepted(frame: pd.DataFrame, text: str) -> None:
    line = next(ln for ln in text.splitlines() if ln.startswith("pandas_categorical:"))
    parsed = json.loads(line.removeprefix("pandas_categorical:"))
    assert isinstance(parsed, list) and len(parsed) == len(CATEGORICAL)
    assert all(isinstance(categories, list) and len(categories) > 0 for categories in parsed)

    scalars = _pandas_categorical(json.dumps([["7"], [1], [2.5], [True], ["30-39"]]))(text)
    model = NoShowModel.from_text(scalars, "1", 0.5)
    assert model.predict_frame(frame.iloc[:2]).shape == (2,)


@pytest.mark.parametrize("case", CRAFTED)
def test_crafted_model_is_rejected_before_lightgbm(case: str, text: str, monkeypatch: pytest.MonkeyPatch) -> None:
    craft, message = CRAFTED[case]
    crafted = craft(text)
    assert crafted != text
    native = Mock()
    monkeypatch.setattr(lgb, "Booster", native)
    # The attacker can also write the matching hash: it is stored next to the model.
    with pytest.raises(InvalidModelTextError, match=message):
        NoShowModel.from_text(crafted, "2", 0.5, hashlib.sha256(crafted.encode()).hexdigest())
    native.assert_not_called()


def test_linear_model_from_lightgbm_is_rejected(frame: pd.DataFrame) -> None:
    linear = str(_train(frame, 2, linear_tree=True).model_to_string())
    with pytest.raises(InvalidModelTextError):
        validate_model_text(linear, FEATURES)


@pytest.mark.parametrize(
    "case",
    [
        "node index too large",
        "pandas_categorical duplicate int and bool",
        "pandas_categorical duplicate int and float",
        "pandas_categorical empty column",
        "missing pandas_categorical",
        "many blank lines after pandas_categorical",
    ],
)
def test_holder_keeps_the_running_model_when_a_new_one_is_crafted(
    case: str, tmp_path: Path, frame: pd.DataFrame, booster: lgb.Booster, text: str, caplog: pytest.LogCaptureFixture
) -> None:
    reg = FileRegistry(tmp_path)
    good = reg.register(text, {"threshold": 0.5}, "card")
    reg.set_alias("production", good)
    holder = ModelHolder(reg, False)
    assert holder.refresh()

    craft, expected_message = CRAFTED[case]
    bad = reg.register(craft(text), {"threshold": 0.5}, "card")
    assert json.loads((tmp_path / "models" / bad / "meta.json").read_text())["modelSha256"]
    reg.set_alias("production", bad)
    assert not holder.refresh()
    running = holder.production()
    assert running is not None and running[0].version == good
    np.testing.assert_array_equal(running[0].predict_frame(frame.iloc[:2]), booster.predict(frame.iloc[:2][FEATURES]))
    assert expected_message in caplog.text


def test_traceback_does_not_repeat_model_content(text: str) -> None:
    lists = json.dumps([["\ud800"]] * len(CATEGORICAL)).replace("\\", r"\\")
    with pytest.raises(InvalidModelTextError) as caught:
        validate_model_text(_pandas_categorical(lists)(text), FEATURES)
    assert "ud800" not in "".join(traceback.format_exception(caught.value))
