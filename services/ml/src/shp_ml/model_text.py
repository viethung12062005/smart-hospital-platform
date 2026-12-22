"""Strict structural check of a LightGBM text model, run before the text reaches the native parser.

LightGBM (<= 4.7.0, no fixed release) trusts the child and split indices of a text model, so a crafted model makes it
read or write out of bounds (CVE-2026-92786, GHSA-fhjh-xqqj-cjf5). It also crashes on a malformed parameter line. This
check accepts only the format that our own training writes (one binary-objective model, constant leaves) and rejects
everything else.

Error messages name the tree and the field but never repeat model content, so they are safe to log.
"""

import json
import math
import re
from collections.abc import Sequence
from typing import Any, NoReturn

import pandas as pd

from shp_ml.features import CATEGORICAL

MAX_LEAVES = 1024  # training uses 31 at most; also bounds the depth of recursive native code

_INT = re.compile(r"-?[0-9]{1,10}")
_FLOAT = re.compile(r"-?[0-9]+(\.[0-9]+)?(e[+-]?[0-9]{1,3})?")
# No quote, backslash or control character: LightGBM copies the values unescaped into a JSON text.
_PARAMETER = re.compile(r"\[[A-Za-z0-9_]+: [^\"\\\x00-\x1f\x7f]*\]")
_IMPORTANCE = re.compile(r"[A-Za-z0-9_]+=[0-9]+")
_END = "end of trees\n"
_HEADER = frozenset(
    {
        "version",
        "num_class",
        "num_tree_per_iteration",
        "label_index",
        "max_feature_idx",
        "objective",
        "feature_names",
        "feature_infos",
        "tree_sizes",
    }
)
_NODE_INTS = ("split_feature", "decision_type", "left_child", "right_child", "internal_count")
_NODE_FLOATS = ("split_gain", "threshold", "internal_value", "internal_weight")
_TREE = frozenset(
    {"num_leaves", "num_cat", "leaf_value", "leaf_weight", "leaf_count", "is_linear", "shrinkage"}
    | set(_NODE_INTS)
    | set(_NODE_FLOATS)
)
_CATEGORICAL = frozenset({"cat_boundaries", "cat_threshold"})
_MAX_DECISION_TYPE = 11  # bit 0 categorical, bit 1 default left, bits 2-3 missing type (0, 1 or 2)


class InvalidModelTextError(ValueError):
    """The model text is not a well-formed model of this service; it was not given to LightGBM."""


def _fields(lines: Sequence[str], where: str) -> dict[str, str]:
    out: dict[str, str] = {}
    for line in lines:
        key, sep, value = line.partition("=")
        if not sep or "=" in value:
            raise InvalidModelTextError(f"{where}: malformed line")
        if key in out:
            raise InvalidModelTextError(f"{where}: repeated field")
        out[key] = value
    return out


def _ints(fields: dict[str, str], key: str, size: int | None, where: str) -> list[int]:
    items = fields[key].split(" ") if fields[key] else []
    if not all(_INT.fullmatch(i) for i in items):
        raise InvalidModelTextError(f"{where}: {key} is not a list of integers")
    if size is not None and len(items) != size:
        raise InvalidModelTextError(f"{where}: {key} has {len(items)} values, expected {size}")
    return [int(i) for i in items]


def _floats(fields: dict[str, str], key: str, size: int, where: str, *, allow_inf: bool = False) -> list[float]:
    items = fields[key].split(" ") if fields[key] else []
    values: list[float] = []
    for item in items:
        if allow_inf and item == "inf":
            values.append(float("inf"))
            continue
        if not _FLOAT.fullmatch(item):
            raise InvalidModelTextError(f"{where}: {key} is not a list of finite numbers")
        value = float(item)
        if not math.isfinite(value):
            raise InvalidModelTextError(f"{where}: {key} is not a list of finite numbers")
        values.append(value)
    if len(values) != size:
        raise InvalidModelTextError(f"{where}: {key} has {len(values)} values, expected {size}")
    return values


def _check_shape(left: list[int], right: list[int], leaves: int, where: str) -> None:
    """Every node and every leaf is reached exactly once from the root (so there is no cycle and no orphan)."""
    nodes = leaves - 1
    seen_nodes = {0}
    seen_leaves: set[int] = set()
    stack = [0]
    while stack:
        node = stack.pop()
        for child in (left[node], right[node]):
            index, seen, limit = (child, seen_nodes, nodes) if child >= 0 else (~child, seen_leaves, leaves)
            if index >= limit:
                raise InvalidModelTextError(f"{where}: child index outside the tree")
            if index in seen:
                raise InvalidModelTextError(f"{where}: node or leaf reached more than once")
            seen.add(index)
            if child >= 0:
                stack.append(child)
    if len(seen_nodes) != nodes or len(seen_leaves) != leaves:
        raise InvalidModelTextError(f"{where}: node or leaf not reachable from the root")


def _check_categorical(
    fields: dict[str, str], decision: list[int], threshold: list[float], num_cat: int, where: str
) -> None:
    # The threshold of a categorical node is the index of its category set; every set belongs to one node.
    used = sorted(t for d, t in zip(decision, threshold, strict=True) if d & 1)
    if used != list(range(num_cat)):
        raise InvalidModelTextError(f"{where}: categorical nodes do not match num_cat")
    if num_cat == 0:
        return
    bounds = _ints(fields, "cat_boundaries", num_cat + 1, where)
    if bounds[0] != 0 or any(b <= a for a, b in zip(bounds, bounds[1:], strict=False)):
        raise InvalidModelTextError(f"{where}: cat_boundaries is not increasing from 0")
    if any(not 0 <= v < 2**32 for v in _ints(fields, "cat_threshold", bounds[-1], where)):
        raise InvalidModelTextError(f"{where}: cat_threshold outside 32 bits")


def _check_tree(block: str, index: int, features: int) -> None:
    where = f"tree {index}"
    lines = block.rstrip("\n").split("\n")
    # LightGBM stops at the first empty line, so an empty line inside a block would hide text from it or from us.
    if lines[0] != f"Tree={index}" or "" in lines or not block.endswith("\n\n"):
        raise InvalidModelTextError(f"{where}: tree_sizes does not match the tree blocks")
    fields = _fields(lines[1:], where)
    if not _TREE <= fields.keys():
        raise InvalidModelTextError(f"{where}: missing field")
    leaves = _ints(fields, "num_leaves", 1, where)[0]
    num_cat = _ints(fields, "num_cat", 1, where)[0]
    if not 1 <= leaves <= MAX_LEAVES:
        raise InvalidModelTextError(f"{where}: num_leaves outside 1..{MAX_LEAVES}")
    if not 0 <= num_cat < leaves:
        raise InvalidModelTextError(f"{where}: num_cat outside the number of nodes")
    if fields.keys() != (_TREE | _CATEGORICAL if num_cat else _TREE):
        raise InvalidModelTextError(f"{where}: unexpected or missing field")
    if fields["is_linear"] != "0":
        raise InvalidModelTextError(f"{where}: linear trees are not supported")

    nodes = leaves - 1
    ints = {k: _ints(fields, k, nodes, where) for k in _NODE_INTS}
    floats = {k: _floats(fields, k, nodes, where, allow_inf=(k == "threshold")) for k in _NODE_FLOATS}
    _floats(fields, "shrinkage", 1, where)
    _floats(fields, "leaf_value", leaves, where)
    # LightGBM writes these two empty for a single-leaf tree and does not read them back in that case.
    if leaves > 1 or fields["leaf_weight"]:
        _floats(fields, "leaf_weight", leaves, where)
    if leaves > 1 or fields["leaf_count"]:
        _ints(fields, "leaf_count", leaves, where)

    if any(not 0 <= f < features for f in ints["split_feature"]):
        raise InvalidModelTextError(f"{where}: split_feature outside the feature list")
    if any(not 0 <= d <= _MAX_DECISION_TYPE for d in ints["decision_type"]):
        raise InvalidModelTextError(f"{where}: unknown decision_type")
    _check_categorical(fields, ints["decision_type"], floats["threshold"], num_cat, where)
    if nodes:
        _check_shape(ints["left_child"], ints["right_child"], leaves, where)


def _reject_json_constant(token: str) -> NoReturn:
    raise ValueError(f"unsupported JSON constant: {token}")


def _is_scalar(value: Any) -> bool:
    return isinstance(value, str | int) or (isinstance(value, float) and math.isfinite(value))


def _check_pandas_categorical(raw: str, categorical_count: int) -> None:
    if not raw.startswith("[") or not raw.endswith("]"):
        raise InvalidModelTextError("parameters: invalid pandas_categorical")
    try:
        parsed: Any = json.loads(raw, parse_constant=_reject_json_constant)
    except (json.JSONDecodeError, ValueError) as exc:
        raise InvalidModelTextError("parameters: invalid pandas_categorical") from exc
    if not isinstance(parsed, list) or len(parsed) != categorical_count:
        raise InvalidModelTextError("parameters: invalid pandas_categorical")
    for categories in parsed:
        if (
            not isinstance(categories, list)
            or not categories
            or not all(_is_scalar(v) for v in categories)
            or len(set(categories)) != len(categories)
        ):
            raise InvalidModelTextError("parameters: invalid pandas_categorical")
        try:
            pd.CategoricalDtype(categories)
        except (TypeError, ValueError) as exc:
            raise InvalidModelTextError("parameters: invalid pandas_categorical") from exc


def _check_parameters(tail: str, categorical_count: int) -> None:
    """Check the text after the trees: importances, one parameter section, then the category lists.

    LightGBM reads every line between "parameters:" and "end of parameters" without checking it, and crashes on one that
    is not `[name: value]`. Any other line is refused too, so the section cannot start where this check does not look.
    Only the single trailing newline written by Booster.model_to_string() is allowed after `pandas_categorical:`, so
    LightGBM's metadata loader (which reads from the end of the text) always parses the exact same category lists.
    """
    if "\r" in tail:
        raise InvalidModelTextError("parameters: unexpected characters")
    lines = tail.split("\n")
    state = "before"
    for index, line in enumerate(lines):
        if state == "last":
            if index != len(lines) - 1 or line != "":
                raise InvalidModelTextError("parameters: unexpected line")
            state = "done"
            continue
        if not line:
            continue
        if state == "inside":
            if line == "end of parameters":
                state = "after"
            elif not _PARAMETER.fullmatch(line):
                raise InvalidModelTextError("parameters: malformed line")
        elif state == "before" and line == "parameters:":
            state = "inside"
        elif state == "after" and line.startswith("pandas_categorical:"):
            _check_pandas_categorical(line.removeprefix("pandas_categorical:"), categorical_count)
            state = "last"
        elif state != "before" or not (line == "feature_importances:" or _IMPORTANCE.fullmatch(line)):
            raise InvalidModelTextError("parameters: unexpected line")
    if state == "inside":
        raise InvalidModelTextError("parameters: no end")
    if state == "last":
        raise InvalidModelTextError("parameters: unexpected line")
    if state != "done":
        raise InvalidModelTextError("parameters: missing pandas_categorical")


def validate_model_text(text: str, features: Sequence[str], categorical_count: int = len(CATEGORICAL)) -> None:
    """Raise InvalidModelTextError unless `text` is a well-formed model over exactly these features."""
    head, sep, tail = text.partition(_END)
    if not sep:
        raise InvalidModelTextError("header: no end of trees")
    # Tree sizes are byte offsets: with ASCII only, characters and bytes are the same.
    if not head.isascii() or "\r" in head or "\0" in text:
        raise InvalidModelTextError("header: unexpected characters")
    start = head.find("\nTree=") + 1
    header = head[:start].rstrip("\n").split("\n")
    if not start or header[0] != "tree":
        raise InvalidModelTextError("header: not a LightGBM text model")
    fields = _fields(header[1:], "header")
    if fields.keys() != _HEADER:
        raise InvalidModelTextError("header: unexpected or missing field")
    expected = {
        "version": "v4",
        "num_class": "1",
        "num_tree_per_iteration": "1",
        "label_index": "0",
        "max_feature_idx": str(len(features) - 1),
        "objective": "binary sigmoid:1",
        "feature_names": " ".join(features),
    }
    for key, value in expected.items():
        if fields[key] != value:
            raise InvalidModelTextError(f"header: unexpected {key}")
    if len(fields["feature_infos"].split(" ")) != len(features):
        raise InvalidModelTextError("header: feature_infos does not match the feature list")

    position = start
    for index, size in enumerate(_ints(fields, "tree_sizes", None, "header")):
        if size <= 0 or position + size > len(head):
            raise InvalidModelTextError("header: tree_sizes does not match the tree blocks")
        _check_tree(head[position : position + size], index, len(features))
        position += size
    if position != len(head):
        raise InvalidModelTextError("header: tree_sizes does not match the tree blocks")
    _check_parameters(tail, categorical_count)
