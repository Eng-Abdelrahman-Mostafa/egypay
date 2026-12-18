#!/usr/bin/env python3
"""Write (or check) spec/behaviour/operations.md: every vector operation, what it runs, its input and
expected keys, and the suites that use it.

    python3 spec/tools/catalogue.py           # rewrite
    python3 spec/tools/catalogue.py --check   # fail if stale, or if an operation has no description
"""

import collections
import glob
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
VECTORS = ROOT / "spec" / "vectors" / "egypay"
OUT = ROOT / "spec" / "behaviour" / "operations.md"

DESCRIPTIONS = {
    "circuit.sequence": "Drive a circuit breaker (`threshold`, `cooldown` zero|long) through `record`/`check` steps; `closed` lists each check.",
    "config.env_name": "The environment-variable segment of a gateway name.",
    "config.parse": "Parse a mode, amount policy or storage word; `parsed` is null when unknown.",
    "crypt.decrypt": "Decrypt a Laravel `Crypt` payload with `app_key`; `serialized` selects `decrypt` (then PHP-unserialize) or `decryptString`.",
    "db.schema": "Run the migrations (with the spatie settings table) on a fresh database of `engine` and read the tables, columns and indexes back from the catalogue.",
    "error.classify": "Build the error `{code, …}` and report allows_failover, is_ambiguous, is_outage, is_signature_failure and the webhook status.",
    "fees.fee": "One fee rule's fee on an amount.",
    "fees.quote": "A fee schedule's quote for a provider, amount and method, and the payer surcharge.",
    "fx.convert": "Exact currency conversion with one rounding to the step.",
    "fx.refund_share": "The presentment share of a base-currency refund.",
    "gateway.cancel": "Cancel `payment` with the driver `config`, against canned `responses`.",
    "gateway.capabilities": "What the built-in `driver` declares.",
    "gateway.capture": "Capture `amount` of `payment`.",
    "gateway.charge_saved": "Charge the saved `card` for `request`.",
    "gateway.checkout": "Start a checkout for `request`; `expected.requests` are the HTTP calls made.",
    "gateway.claims_webhook": "Which of `drivers` claim `request` on the single webhook URL, by shape only.",
    "gateway.complete": "Complete a payer-approved `payment` (PayPal capture).",
    "gateway.inquire": "Inquire `payment`.",
    "gateway.parse_webhook": "Verify and parse the webhook `request` at `now`.",
    "gateway.provider_methods": "The methods the provider lists for `amount`.",
    "gateway.refund": "Refund `refund` of `payment`.",
    "gateway.verify_return": "Verify a browser return `request`.",
    "gateway.verify_webhook": "Verify (asynchronously, fetching `certificates` by URL) and parse the webhook `request` at `now`.",
    "gateway.void": "Void `payment`.",
    "money.currency": "A currency's exponent and numeric code.",
    "money.from_decimal": "A decimal major-unit amount → minor units (never rounded).",
    "money.to_decimal": "Minor units → the decimal string.",
    "php.serialize": "PHP `serialize()` of a JSON value.",
    "php.unserialize": "PHP `unserialize()` into JSON.",
    "routing.evaluate": "Plan the merged rules for a context and refilter against gateway facts.",
    "routing.merge": "Layer rule documents into the merged rules with diagnostics and the canonical hash.",
    "routing.refilter": "Re-apply live facts to a stored decision.",
    "routing.resolve_country": "Resolve the payer's country from signals with a precedence.",
    "routing.validate": "Validate rules against gateway facts: error and warning codes.",
    "scope.parse": "Parse a scope name; the owner key stored in `tenant_id`.",
    "secret.is_sensitive_key": "Whether a key name is always redacted.",
    "secret.redact": "Redact a JSON value and a text with a driver's secrets.",
    "settings.credentials": "Resolve a driver config from spatie settings rows through a credential map.",
    "settings.looks_encrypted": "Whether a value is a Laravel `Crypt` payload.",
    "signature.primitives": "The shared digests and encodings (`input.function` names one).",
    "signature.paypal": "Verify a PayPal transmission (RSA-SHA256 over id|time|webhook id|CRC-32) with a test certificate.",
    "signature.paypal_crc32": "CRC-32 (IEEE) of a body as an unsigned decimal.",
    "signature.stripe": "Verify a `Stripe-Signature` header with secrets, a clock and a tolerance.",
    "status.flags": "Whether a status counts as paid, open, unsuccessful.",
    "status.transition": "Whether a payment may move from one status to another.",
}
PER_DRIVER = {
    "signature.": "The driver's signed strings and digests (`input.function` names one; `expected.message` is the string to sign).",
    "status_map.": "The driver's provider-status table (`input.function` names one).",
}


def describe(operation):
    if operation in DESCRIPTIONS:
        return DESCRIPTIONS[operation]
    for prefix, text in PER_DRIVER.items():
        if operation.startswith(prefix):
            return text
    return None


def keys(values):
    found = set()
    for value in values:
        if isinstance(value, dict):
            found |= set(value)
    return ", ".join(f"`{k}`" for k in sorted(found)) or "—"


def render():
    ops = collections.defaultdict(lambda: {"suites": [], "cases": 0, "inputs": [], "expected": [], "profiles": set()})
    for path in sorted(glob.glob(str(VECTORS / "**" / "*.json"), recursive=True)):
        suite = json.loads(Path(path).read_text())
        for case in suite["cases"]:
            operation = case.get("operation", suite.get("operation"))
            entry = ops[operation]
            if suite["suite"] not in entry["suites"]:
                entry["suites"].append(suite["suite"])
            entry["cases"] += 1
            entry["inputs"].append(case["input"])
            entry["expected"].append(case["expected"])
            entry["profiles"].add(case.get("profile", suite.get("profile", "core")))
    lines = [
        "# Operations",
        "",
        "GENERATED by `spec/tools/catalogue.py` from the vectors. Every operation a runner must",
        "dispatch, with the input and expected keys its cases use. Encodings: [vectors.md](vectors.md).",
        "",
        "| Operation | What it runs | Input keys | Expected keys | Profiles | Cases | Suites |",
        "|---|---|---|---|---|---|---|",
    ]
    missing = []
    for operation in sorted(ops):
        entry = ops[operation]
        text = describe(operation)
        if text is None:
            missing.append(operation)
            text = "?"
        suites = ", ".join(f"`{s}`" for s in entry["suites"][:6]) + (" …" if len(entry["suites"]) > 6 else "")
        lines.append(
            f"| `{operation}` | {text} | {keys(entry['inputs'])} | {keys(entry['expected'])} | "
            f"{', '.join(sorted(entry['profiles']))} | {entry['cases']} | {suites} |"
        )
    return "\n".join(lines) + "\n", missing


def main():
    text, missing = render()
    problems = [f"operation {op} has no description in spec/tools/catalogue.py" for op in missing]
    if "--check" in sys.argv:
        if not OUT.exists() or OUT.read_text() != text:
            problems.append("spec/behaviour/operations.md is stale: run python3 spec/tools/catalogue.py")
    else:
        OUT.write_text(text)
        print(f"wrote {OUT.relative_to(ROOT)}")
    for problem in problems:
        print(f"error: {problem}")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
