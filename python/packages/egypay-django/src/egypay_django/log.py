"""egypay's logs on Python's logging (the ``egypay`` logger)."""

from __future__ import annotations

import logging
from typing import Any

from egypay.gateway.json import encode_json

__all__ = ["PythonLogger"]


class PythonLogger:
    """An egypay Logger writing to a :class:`logging.Logger` (``egypay`` by default); the
    attributes are appended as JSON and passed as ``extra={"egypay": attrs}``."""

    def __init__(self, logger: logging.Logger | None = None) -> None:
        self._logger = logger if logger is not None else logging.getLogger("egypay")

    def _log(self, level: int, message: str, attrs: dict[str, Any] | None) -> None:
        if not self._logger.isEnabledFor(level):
            return
        text = message
        if attrs:
            try:
                text = f"{message} {encode_json(attrs)}"
            except Exception:
                text = f"{message} {attrs!r}"
        self._logger.log(level, text, extra={"egypay": attrs or {}})

    def debug(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        self._log(logging.DEBUG, message, attrs)

    def info(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        self._log(logging.INFO, message, attrs)

    def warn(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        self._log(logging.WARNING, message, attrs)

    def error(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        self._log(logging.ERROR, message, attrs)
