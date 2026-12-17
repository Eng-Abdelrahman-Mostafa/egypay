//! Running work in the scope a tenant key names.

use std::future::Future;

#[cfg(not(feature = "tenancy"))]
use crate::error::Error;
use crate::error::Result;

/// Run `future` inside the tenant `tenant_key` names (`""`: as is, central).
///
/// With the `tenancy` feature the tenant is looked up and `future` runs in its scope (its
/// credentials, its database). Without it a non-empty key is [`Error::NotFound`](crate::Error::NotFound): nothing runs
/// for a tenant that can't be entered.
///
/// # Errors
///
/// [`Error::NotFound`](crate::Error::NotFound) for an unknown tenant, and tenancy errors.
pub async fn in_tenant<F: Future>(tenant_key: &str, future: F) -> Result<F::Output> {
    if tenant_key.is_empty() {
        return Ok(future.await);
    }
    #[cfg(feature = "tenancy")]
    {
        crate::tenancy::run_in(tenant_key, future).await
    }
    #[cfg(not(feature = "tenancy"))]
    {
        drop(future);
        Err(Error::NotFound(format!("tenant `{tenant_key}`")))
    }
}
