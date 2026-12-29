# Changelog

All notable changes to the PyPI package `egypay-fastapi`. Releases are tagged `python/vX.Y.Z` together with
`egypay` and `egypay-django`; the packages follow Semantic Versioning.

## 0.1.0

The first release, for `egypay` 0.1.0 and FastAPI 0.115 or later, on Python 3.11 to 3.15.

- `egypay_router(egypay, admin_dependency=...)`: an `APIRouter` with egypay's webhook, single callback,
  return and status routes, served by egypay's framework-neutral router on the exact body bytes and the
  raw percent-encoded target (at most 1 MiB is read, as in every port; an encoded slash answers 404);
  the routing admin routes behind a FastAPI dependency the application supplies (denied by default);
  `GET /{prefix}/health` (database and worker).
- Every core call runs in FastAPI's threadpool, never on the event loop.
- `get_egypay` and `get_payments` dependencies.
- `create_egypay(settings, database_url=...)`: the manager from the application's settings plus the
  `EGYPAY_*` environment (the environment wins) and a database URL (or `EGYPAY_DATABASE_URL` /
  `DATABASE_URL`).
- `egypay_lifespan(egypay, ...)`: binds the manager to the application, optionally runs the migrations off
  the event loop, runs the `OutboxWorker` in the background and stops it cleanly on shutdown; composes
  with the application's own lifespan either way.
- Works under a `root_path`, a mount or an `include_router` prefix.
