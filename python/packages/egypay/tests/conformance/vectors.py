"""The conformance vector runner's shared pieces: loading suites, comparing JSON values, the vector
encodings (money minors as strings, bytes, errors) and the operation registry.

Handler contract (same as the Node runner): a handler is ``handler(ctx, case) -> value``; the
value is converted with ``to_value`` and compared with ``case.expected`` (key order irrelevant,
numbers as rationals). Raise :class:`NotPorted` for a case this run cannot execute yet (the case
is skipped, never failed). Handler modules live in ``handlers/`` and ``drivervec/`` and are
discovered automatically: a module either defines ``HANDLERS: dict[str, Handler]`` or calls
:func:`register_handlers` / :func:`register_funcs` when imported.
"""

from __future__ import annotations

import base64
import importlib
import pkgutil
import re
import warnings
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, TypeAlias

from egypay.gateway import (
    Ctx,
    EgypayError,
    Json,
    JsonNumber,
    JsonObject,
    Money,
    as_error,
    decode_json,
    encode_json,
    money_from_json,
    to_value,
)

REPO = Path(__file__).resolve().parents[5]
"""The repository root."""
SPEC = REPO / "spec"


@dataclass(eq=False)
class Suite:
    path: Path
    name: str
    operation: str
    raw: JsonObject
    cases: list[Case] = field(default_factory=list)


@dataclass(eq=False)
class Case:
    id: str
    operation: str
    profile: str
    input: JsonObject
    expected: Json
    suite: Suite


class NotPorted(Exception):
    """Raised by a handler for a case this run can't execute (a module not ported yet, an engine
    not configured): the case is skipped."""

    def __init__(self, message: str = "not ported yet") -> None:
        super().__init__(message)


def _walk(directory: Path, out: list[Path]) -> None:
    for path in sorted(directory.iterdir(), key=lambda p: p.name):
        if path.name.startswith("._"):
            continue
        if path.is_dir():
            _walk(path, out)
        elif path.name.endswith(".json"):
            out.append(path)


def load_file(path: Path) -> Suite:
    raw = decode_json(path.read_bytes())
    suite = Suite(
        path=path,
        name=_js_string(raw.get("suite", "")),
        operation=raw["operation"] if isinstance(raw.get("operation"), str) else "",
        raw=raw,
    )
    profile = raw["profile"] if isinstance(raw.get("profile"), str) else "core"
    for m in raw.get("cases") or []:
        suite.cases.append(
            Case(
                id=_js_string(m.get("id")),
                operation=m["operation"] if isinstance(m.get("operation"), str) else suite.operation,
                profile=m["profile"] if isinstance(m.get("profile"), str) else profile,
                input=m["input"] if isinstance(m.get("input"), dict) else {},
                expected=m.get("expected"),
                suite=suite,
            )
        )
    return suite


def load_suites() -> list[Suite]:
    """Every suite under spec/vectors, sorted by path."""
    paths: list[Path] = []
    _walk(SPEC / "vectors", paths)
    return [load_file(p) for p in paths]


def _js_string(value: Any) -> str:
    """String(value) as JavaScript prints JSON values."""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, JsonNumber):
        return value.text
    if isinstance(value, str):
        return value
    return encode_json(value)


js_string = _js_string

# ---------------------------------------------------------------------------------------------
# Comparison

_DECIMAL = re.compile(r"^(-?)(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$", re.ASCII)


def _decimal_key(text: str) -> str:
    """A JSON number's text in a canonical rational form: sign, digits, exponent."""
    m = _DECIMAL.match(text)
    if not m:
        return text
    sign, whole, frac, exp = m.group(1), m.group(2), m.group(3) or "", m.group(4) or "0"
    digits = (whole + frac).lstrip("0")
    exponent = int(exp) - len(frac)
    if digits == "":
        return "0"
    while digits.endswith("0"):
        digits = digits[:-1]
        exponent += 1
    return f"{sign}{digits}e{exponent}"


def json_equal(a: Any, b: Any) -> bool:
    """JSON equality: key order irrelevant, arrays ordered, numbers compared as rationals."""
    if isinstance(a, JsonNumber) or isinstance(b, JsonNumber):
        if not isinstance(a, JsonNumber) or not isinstance(b, JsonNumber):
            return False
        return _decimal_key(a.text) == _decimal_key(b.text)
    if isinstance(a, list):
        return (
            isinstance(b, list)
            and len(a) == len(b)
            and all(json_equal(x, y) for x, y in zip(a, b, strict=True))
        )
    if isinstance(a, dict):
        if not isinstance(b, dict) or len(a) != len(b):
            return False
        return all(k in b and json_equal(v, b[k]) for k, v in a.items())
    if type(a) is not type(b):
        return False
    return bool(a == b)


def diff(actual: Json, expected: Json) -> str:
    if json_equal(actual, expected):
        return ""
    return f"expected {encode_json(expected)}\n     got {encode_json(actual)}"


# ---------------------------------------------------------------------------------------------
# Encodings


def _is_money_shape(m: JsonObject) -> bool:
    return len(m) == 2 and "minor" in m and isinstance(m.get("currency"), str)


def to_vector(value: Any) -> Json:
    """A result in vector form: raw payloads dropped, money minors as strings."""
    return _strip(to_value(value))


def _strip(value: Json) -> Json:
    if isinstance(value, list):
        return [_strip(v) for v in value]
    if isinstance(value, dict):
        for key in ("raw", "raw_request", "raw_response"):
            value.pop(key, None)
        if _is_money_shape(value):
            if isinstance(value["minor"], JsonNumber):
                value["minor"] = value["minor"].text
            return value
        for k in list(value):
            value[k] = _strip(value[k])
        return value
    return value


def error_json(error: object) -> JsonObject:
    """An error in vector form."""
    e = as_error(error)
    out: JsonObject = {"error": e.code_string()}
    if e.code == "not_configured":
        out["missing"] = e.missing
    elif e.code == "unsupported":
        out["operation"] = e.operation
    elif e.code == "provider":
        out["status"] = JsonNumber(str(e.status)) if e.status != 0 else None
    return out


def result_json(run: Callable[[], Any]) -> JsonObject:
    """`{"result": ...}` or the error, from calling run (egypay errors only; others propagate)."""
    try:
        return {"result": to_vector(run())}
    except EgypayError as error:
        return error_json(error)


def bytes_(value: Any) -> bytes:
    """Bytes from `{"utf8": ...}`, `{"base64": ...}` or a base64 string."""
    if isinstance(value, str):
        return base64.b64decode(value)
    if isinstance(value, dict):
        if isinstance(value.get("utf8"), str):
            return str(value["utf8"]).encode("utf-8", errors="surrogatepass")
        if isinstance(value.get("base64"), str):
            return base64.b64decode(value["base64"])
    raise ValueError(f"bytes need `utf8` or `base64`: {encode_json(value)}")


def bytes_json(b: bytes) -> JsonObject:
    """Bytes in vector form: utf8 when valid, else base64."""
    try:
        return {"utf8": b.decode("utf-8")}
    except UnicodeDecodeError:
        return {"base64": base64.b64encode(b).decode("ascii")}


def str_(m: JsonObject, key: str) -> str:
    v = m.get(key)
    if not isinstance(v, str):
        raise ValueError(f"`{key}` is not a string in {encode_json(m)}")
    return v


def opt_str(m: JsonObject, key: str) -> str | None:
    v = m.get(key)
    return v if isinstance(v, str) else None


def int_(m: JsonObject, key: str) -> int:
    v = m.get(key)
    if isinstance(v, str) and re.fullmatch(r"\s*[+-]?[0-9]+\s*", v):
        return int(v.strip())
    if isinstance(v, JsonNumber):
        b = v.to_big_int()
        if b is not None:
            return b
    raise ValueError(f"`{key}` is not an integer: {encode_json(v)}")


def obj(m: JsonObject, key: str) -> JsonObject:
    v = m.get(key)
    return v if isinstance(v, dict) else {}


def money(value: Any) -> Money:
    return money_from_json(value)


def money_json(m: Money) -> JsonObject:
    return {"minor": str(m.minor), "currency": m.currency}


def string_map(input: JsonObject, key: str) -> dict[str, str]:
    """String values of an object."""
    out: dict[str, str] = {}
    for k, v in obj(input, key).items():
        if not isinstance(v, str):
            raise ValueError(f"`input.{key}.{k}` must be a string")
        out[k] = v
    return out


# ---------------------------------------------------------------------------------------------
# The registry

Handler: TypeAlias = Callable[[Ctx, Case], Any]
Func: TypeAlias = Callable[[JsonObject], Any]

_handlers: dict[str, Handler] = {}
_funcs: dict[str, dict[str, Func]] = {}


def register_handlers(table: dict[str, Handler]) -> None:
    """Register operation handlers."""
    _handlers.update(table)


def register_funcs(operation: str, table: dict[str, Func]) -> None:
    """Register `input.function` dispatch tables (`signature.<driver>`, `status_map.<driver>`). An
    egypay error raised by a function becomes `{"error": code}`."""
    m = _funcs.get(operation)
    if m is None:
        m = {}
        _funcs[operation] = m

        def dispatch(ctx: Ctx, c: Case) -> Any:
            name = str_(c.input, "function")
            f = _funcs.get(operation, {}).get(name)
            if f is None:
                raise ValueError(f"{operation}: no function `{name}`")
            try:
                return f(c.input)
            except EgypayError as error:
                return {"error": error.code_string()}

        _handlers[operation] = dispatch
    m.update(table)


def all_handlers() -> dict[str, Handler]:
    return _handlers


_loaded = False


def load_handlers() -> None:
    """Import every module of handlers/ and drivervec/ (once), registering their HANDLERS."""
    global _loaded
    if _loaded:
        return
    _loaded = True
    base = __name__.rsplit(".", 1)[0]
    for package in ("handlers", "drivervec"):
        pkg = importlib.import_module(f"{base}.{package}")
        for info in sorted(pkgutil.iter_modules(pkg.__path__), key=lambda i: i.name):
            if info.name.startswith("_"):
                continue
            try:
                module = importlib.import_module(f"{base}.{package}.{info.name}")
            except ModuleNotFoundError as error:
                # A module whose subject (an egypay module) isn't ported yet: its operations stay
                # unhandled (skipped). Any other import failure is a bug and propagates.
                if not (error.name or "").startswith("egypay"):
                    raise
                warnings.warn(f"conformance: {package}/{info.name} not loaded: {error}", stacklevel=1)
                continue
            table = getattr(module, "HANDLERS", None)
            if isinstance(table, dict):
                register_handlers(table)


def run_case(ctx: Ctx, c: Case) -> str:
    """Run one case: '' when it passes, else the failure. NotPorted propagates."""
    handler = _handlers.get(c.operation)
    if handler is None:
        return f"no operation `{c.operation}` in the Python dispatcher"
    actual = handler(ctx, c)
    return diff(to_value(actual), c.expected)


def signed(message: str, input: JsonObject, sign: Callable[[str, str], str]) -> JsonObject:
    """A string result value or a signature with the key, like the drivers' signing helpers."""
    out: JsonObject = {"message": message}
    if isinstance(input.get("key"), str):
        out["signature"] = sign(input["key"], message)
    return out
