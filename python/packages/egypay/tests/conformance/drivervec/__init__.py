"""Per-driver vector hooks (``signature.<driver>``, ``status_map.<driver>`` and driver-specific
operations), one module per driver, discovered like the handlers: a module defines
``HANDLERS = {operation: handler}`` or calls ``register_handlers`` / ``register_funcs`` (from
``..vectors``) when imported. Import the driver lazily or at module level; a module that fails to
import (driver not ported yet) is skipped with a warning and its cases are skipped."""
