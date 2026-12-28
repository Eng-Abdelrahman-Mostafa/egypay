"""String helpers shared by the gateway modules: the whitespace sets of the reference runtimes."""

from __future__ import annotations

# JavaScript's String.prototype.trim() whitespace and line terminators.
_JS_WHITESPACE = (
    "\t\n\v\f\r \u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a"
    "\u2028\u2029\u202f\u205f\u3000\ufeff"
)

# Go's unicode.IsSpace (strings.TrimSpace).
_GO_WHITESPACE = (
    "\t\n\v\f\r \u0085\u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009"
    "\u200a\u2028\u2029\u202f\u205f\u3000"
)


def js_trim(value: str) -> str:
    """Trim like JavaScript's String.prototype.trim()."""
    return value.strip(_JS_WHITESPACE)


def go_trim_space(value: str) -> str:
    """Trim like Go's strings.TrimSpace."""
    return value.strip(_GO_WHITESPACE)


def is_ascii_digits(value: str) -> bool:
    """Whether value is one or more ASCII digits (Python's isdigit() also takes other scripts)."""
    return value != "" and all("0" <= c <= "9" for c in value)


def is_ascii_integer(value: str) -> bool:
    """`-?[0-9]+`."""
    return is_ascii_digits(value[1:] if value.startswith("-") else value)
