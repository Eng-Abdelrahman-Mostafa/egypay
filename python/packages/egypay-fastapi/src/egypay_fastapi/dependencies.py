"""FastAPI dependencies: the application's egypay manager and its payment service."""

from __future__ import annotations

from typing import TYPE_CHECKING, cast

from fastapi import Request

if TYPE_CHECKING:
    from egypay.manager import Egypay
    from egypay.payments import Payments

__all__ = ["get_egypay", "get_payments"]


def get_egypay(request: Request) -> Egypay:
    """The application's egypay manager (``app.state.egypay``, set by :func:`egypay_lifespan`).

    ``egypay: Egypay = Depends(get_egypay)``. egypay's core is synchronous: call it from a plain
    ``def`` endpoint (FastAPI runs those in its threadpool) or through
    ``await run_in_threadpool(...)``, never directly from an ``async def`` endpoint.
    """
    egypay = getattr(request.app.state, "egypay", None)
    if egypay is None:
        raise RuntimeError(
            "egypay is not bound to this application: use FastAPI(lifespan=egypay_lifespan(egypay)) "
            "or set app.state.egypay"
        )
    return cast("Egypay", egypay)


def get_payments(request: Request) -> Payments:
    """The payment service of the application's egypay manager (see :func:`get_egypay`)."""
    return get_egypay(request).payments()
