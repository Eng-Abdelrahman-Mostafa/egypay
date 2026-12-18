//! The HTTP routes: webhooks, browser returns and the opt-in status endpoint.
//!
//! The service provider registers them (outside the `web` and `api` middleware groups, so no
//! CSRF check or body-reading middleware touches the raw bytes). To register them yourself, set
//! `EGYPAY_ROUTES=false` and call [`routes`] in a route file **without** a middleware group:
//!
//! ```no_run
//! # fn configure(routing: &mut laravel::routing::Routing) {
//! routing.routes(egypay::routes);
//! # }
//! ```
//!
//! | Route | Purpose |
//! | --- | --- |
//! | `ANY /{prefix}/webhooks/{driver}/{tenant?}` | provider webhooks (signature verified over the raw body) |
//! | `ANY /{prefix}/callback/{tenant?}` | one webhook URL for every gateway: the provider is the one whose signature verifies |
//! | `GET\|POST /{prefix}/return/{driver}/{tenant?}` | browser return: verify, inquire, redirect |
//! | `GET /{prefix}/transactions/{reference}/{tenant?}` | polling status (404 unless `EGYPAY_STATUS_ROUTE=true`) |

use laravel::axum::body::{Body, Bytes};
use laravel::axum::http::{HeaderMap, Method, StatusCode, Uri, header};
use laravel::axum::response::Response;
use laravel::routing::{Params, Router};

use crate::config::EgypayConfig;
use crate::gateway::IncomingRequest;
use crate::payments::Payments;
use crate::scope::Scope;
use crate::status::PaymentStatus;
use crate::store;

/// The scope a URL's tenant segment names (none: central).
///
/// Without the `tenancy` feature there are no tenant URLs: one is [`crate::Error::NotFound`].
fn url_scope(tenant: Option<String>) -> crate::Result<Scope> {
    match tenant.filter(|tenant| !tenant.is_empty()) {
        #[cfg(feature = "tenancy")]
        Some(tenant) => Ok(Scope::Tenant(tenant)),
        #[cfg(not(feature = "tenancy"))]
        Some(tenant) => Err(crate::Error::NotFound(format!("tenant `{tenant}`"))),
        None => Ok(Scope::Central),
    }
}

/// Payments for `scope`, inside it.
async fn payments_in(scope: &Scope) -> crate::Result<Payments> {
    Ok(Payments::current().await?.scope(scope.clone()))
}

/// Register the routes under the default `egypay` prefix.
pub fn routes(router: &mut Router) {
    routes_with_prefix(router, "egypay");
}

/// Register the routes under the prefix of `config`.
pub fn routes_with(router: &mut Router, config: &EgypayConfig) {
    routes_with_prefix(router, &config.prefix);
}

/// Register the routes under `prefix`.
pub fn routes_with_prefix(router: &mut Router, prefix: &str) {
    let prefix = format!("/{}", prefix.trim_matches('/'));
    router.prefix(&prefix).group(|route| {
        route.any("/webhooks/{driver}/{tenant?}", webhook);
        route.any("/callback/{tenant?}", callback);
        route.on(
            &[Method::GET, Method::POST],
            "/return/{driver}/{tenant?}",
            return_page,
        );
        route.get("/transactions/{reference}/{tenant?}", status);
    });
}

fn incoming(method: &Method, headers: &HeaderMap, uri: &Uri, body: &Bytes) -> IncomingRequest {
    let mut request = IncomingRequest::post(body.to_vec());
    request.method = method.as_str().to_owned();
    for (name, value) in headers {
        if let Ok(value) = value.to_str() {
            request
                .headers
                .insert(name.as_str().to_ascii_lowercase(), value.to_owned());
        }
    }
    if let Some(query) = uri.query() {
        request.query = form_urlencoded::parse(query.as_bytes())
            .into_owned()
            .collect();
    }
    request
}

fn respond(status: u16, content_type: &str, body: String) -> Response {
    Response::builder()
        .status(StatusCode::from_u16(status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR))
        .header(header::CONTENT_TYPE, content_type)
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from(body))
        .unwrap_or_default()
}

fn json_error(status: u16, message: &str) -> Response {
    respond(
        status,
        "application/json",
        serde_json::json!({ "error": message }).to_string(),
    )
}

fn redirect(url: &str) -> Response {
    Response::builder()
        .status(StatusCode::SEE_OTHER)
        .header(header::LOCATION, url)
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::empty())
        .unwrap_or_default()
}

async fn webhook(
    Params((driver, tenant)): Params<(String, Option<String>)>,
    method: Method,
    headers: HeaderMap,
    uri: Uri,
    body: Bytes,
) -> Response {
    let request = incoming(&method, &headers, &uri, &body);
    let scope = match url_scope(tenant) {
        Ok(scope) => scope,
        Err(error) => return tenant_error(&error),
    };
    let handled = scope
        .run(async {
            let payments = payments_in(&scope).await?;
            Ok::<_, crate::Error>(
                Box::pin(crate::webhook::handle(&payments, &driver, &request)).await,
            )
        })
        .await;
    match handled {
        Ok(Ok(response)) => respond(response.status, response.content_type, response.body),
        Ok(Err(error)) => json_error(error.webhook_status(), "webhook could not be handled"),
        Err(error) => tenant_error(&error),
    }
}

async fn callback(
    Params(tenant): Params<Option<String>>,
    method: Method,
    headers: HeaderMap,
    uri: Uri,
    body: Bytes,
) -> Response {
    let request = incoming(&method, &headers, &uri, &body);
    let scope = match url_scope(tenant) {
        Ok(scope) => scope,
        Err(error) => return tenant_error(&error),
    };
    let handled = scope
        .run(async {
            let payments = payments_in(&scope).await?;
            Ok::<_, crate::Error>(Box::pin(crate::webhook::handle_any(&payments, &request)).await)
        })
        .await;
    match handled {
        Ok(Ok(response)) => respond(response.status, response.content_type, response.body),
        Ok(Err(error)) => json_error(error.webhook_status(), "webhook could not be handled"),
        Err(error) => tenant_error(&error),
    }
}

/// An unknown tenant is 404; a tenancy or database failure is 500 so the provider retries.
fn tenant_error(error: &crate::Error) -> Response {
    match error {
        crate::Error::NotFound(_) => json_error(404, "unknown tenant"),
        error => {
            tracing::error!(error = %error, "egypay could not enter the tenant");
            json_error(500, "tenant could not be entered")
        }
    }
}

/// Append `reference` and `status` to a configured page URL.
pub(crate) fn page_url(base: &str, reference: Option<&str>, status: &str) -> String {
    let mut query = form_urlencoded::Serializer::new(String::new());
    if let Some(reference) = reference {
        query.append_pair("reference", reference);
    }
    query.append_pair("status", status);
    let separator = if base.contains('?') { '&' } else { '?' };
    format!("{base}{separator}{}", query.finish())
}

async fn return_page(
    Params((driver, tenant)): Params<(String, Option<String>)>,
    method: Method,
    headers: HeaderMap,
    uri: Uri,
    body: Bytes,
) -> Response {
    let request = incoming(&method, &headers, &uri, &body);
    let scope = match url_scope(tenant) {
        Ok(scope) => scope,
        Err(error) => return tenant_error(&error),
    };
    let target = scope
        .run(async { Box::pin(resolve_return(&scope, &driver, &request)).await })
        .await;
    match target {
        Ok(Ok(url)) => redirect(&url),
        Ok(Err(error)) => json_error(error.webhook_status(), "return could not be handled"),
        Err(error) => tenant_error(&error),
    }
}

/// Where to send the browser: verify what can be verified, inquire, never settle from the return
/// itself.
async fn resolve_return(
    scope: &Scope,
    provider: &str,
    request: &IncomingRequest,
) -> crate::Result<String> {
    let payments = payments_in(scope).await?;
    let owner = payments.owner();
    let pages = payments.egypay().config().returns.clone();
    let driver = payments.driver_for(&owner, provider).await?;
    let outcome = match driver.verify_return(request) {
        Ok(outcome) => outcome,
        Err(error) => {
            tracing::warn!(provider, error = %error, "egypay return failed verification");
            return Ok(page_url(&pages.pending_url, None, "unverified"));
        }
    };
    let payment = payments
        .in_storage(
            &owner,
            store::find_for_provider(
                owner.key(),
                provider,
                outcome.reference.as_deref(),
                outcome.provider_reference.as_deref(),
                None,
            ),
        )
        .await?;
    let Some(payment) = payment else {
        return Ok(page_url(&pages.pending_url, None, "unknown"));
    };
    let status = match payments.sync_payment(&payment).await {
        Ok(applied) => applied.payment.status,
        Err(error) => {
            tracing::warn!(provider, reference = %payment.reference, error = %error, "egypay return inquiry failed");
            payment.status
        }
    };
    let page = if status.is_paid() || status == PaymentStatus::Authorized {
        &pages.success_url
    } else if status.is_unsuccessful() {
        &pages.failure_url
    } else {
        &pages.pending_url
    };
    Ok(page_url(page, Some(&payment.reference), status.as_str()))
}

async fn status(Params((reference, tenant)): Params<(String, Option<String>)>) -> Response {
    let scope = match url_scope(tenant) {
        Ok(scope) => scope,
        Err(error) => return tenant_error(&error),
    };
    let looked_up = scope
        .run(async {
            let payments = payments_in(&scope).await?;
            if !payments.egypay().config().status_route {
                return Ok(None);
            }
            payments.find(&reference).await
        })
        .await;
    match looked_up {
        Ok(Ok(Some(payment))) => {
            respond(200, "application/json", payment.to_frontend().to_string())
        }
        Ok(Ok(None)) => json_error(404, "not found"),
        Ok(Err(error)) => {
            tracing::error!(error = %error, "egypay status lookup failed");
            json_error(500, "status lookup failed")
        }
        Err(error) => tenant_error(&error),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn page_urls_carry_reference_and_status() {
        assert_eq!(
            page_url("/paid", Some("pay_x"), "paid"),
            "/paid?reference=pay_x&status=paid"
        );
        assert_eq!(
            page_url("https://shop.test/r?from=pay", None, "unknown"),
            "https://shop.test/r?from=pay&status=unknown"
        );
    }
}
