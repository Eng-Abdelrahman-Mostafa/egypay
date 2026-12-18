//! Managing routing rules: validation against the owner's live gateways, the rules table, the
//! 0.2-equivalent export, and the opt-in admin routes.
//!
//! The admin routes are off unless `EGYPAY_ROUTING_ADMIN_ROUTES=true`, and even then every
//! request is refused (403) until the application installs a gate with
//! [`Egypay::set_routing_admin_gate`](crate::Egypay::set_routing_admin_gate) that decides who may
//! use them (egypay has no notion of users).
//!
//! | Route | Purpose |
//! | --- | --- |
//! | `POST /{prefix}/routing/simulate/{tenant?}` | a [`Decision`] for a routing context document (writes nothing) |
//! | `POST /{prefix}/routing/validate/{tenant?}` | a [`Report`] for a rule set document (the owner's merged rules without a body) |
//! | `GET /{prefix}/routing/rules/{tenant?}` | the owner's merged rules, in evaluation order |
//! | `PUT /{prefix}/routing/rules/{id}/{tenant?}` | insert or replace one rule in the rules table (validated first) |

use std::sync::Arc;

use laravel::axum::body::{Body, Bytes};
use laravel::axum::http::{HeaderMap, Method, StatusCode, header};
use laravel::axum::response::Response;
use laravel::routing::{Params, Router};
use serde_json::{Value, json};

use crate::error::{Error, Result};
use crate::payments::Payments;
use crate::routing::rules::{Picker, RouteEntry, RuleEntry, RuleSet};
use crate::routing::sources::DatabaseRules;
use crate::routing::validate::Report;
use crate::routing::{Decision, MergedRules, RoutingContext, validate, validate_json};
use crate::scope::Scope;

/// A request to the routing admin routes, as the gate sees it.
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct AdminRequest {
    /// `GET`, `POST` or `PUT`.
    pub method: String,
    /// What it does: `simulate`, `validate`, `rules.list` or `rules.put`.
    pub action: &'static str,
    /// The tenant the URL names (`None`: central).
    pub tenant: Option<String>,
    /// The request headers (lower-case names).
    pub headers: Vec<(String, String)>,
}

impl AdminRequest {
    /// A header's value.
    #[must_use]
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }
}

/// Decides who may use the routing admin routes: the actor's name, or `None` to refuse.
pub type AdminGate = Arc<
    dyn Fn(AdminRequest) -> std::pin::Pin<Box<dyn Future<Output = Option<String>> + Send>>
        + Send
        + Sync,
>;

impl Payments {
    /// Validate the owner's merged rules against its live gateways.
    ///
    /// # Errors
    ///
    /// A rule source or settings failure.
    pub async fn validate_routing_rules(&self) -> Result<Report> {
        let owner = self.owner();
        let layers = self.rule_layers(&owner).await?;
        let (rules, merging) = crate::routing::merge(&layers);
        let facts = self.gateway_facts(&owner).await?;
        let mut report = validate(&rules, &facts, self.egypay().rates().is_available());
        // What merging the layers ignored (a tenant rule naming a locked central rule).
        report.warnings.extend(merging);
        Ok(report)
    }

    /// Validate a rule set document (the JSON of a [`RuleSet`]) against the owner's live
    /// gateways, without storing it.
    ///
    /// # Errors
    ///
    /// A settings failure.
    pub async fn validate_rule_set(&self, document: &Value) -> Result<Report> {
        let owner = self.owner();
        let facts = self.gateway_facts(&owner).await?;
        Ok(validate_json(
            document,
            &facts,
            self.egypay().rates().is_available(),
        ))
    }

    /// Insert or replace one of the owner's rules in the rules table, after validating it
    /// against the owner's gateways; a rule with errors is not stored and the report says why.
    ///
    /// # Errors
    ///
    /// A database error.
    pub async fn put_routing_rule(
        &self,
        entry: &RuleEntry,
        position: Option<i64>,
        updated_by: Option<&str>,
    ) -> Result<Report> {
        let document = json!({ "version": "1", "rules": [entry] });
        let report = self.validate_rule_set(&document).await?;
        if !report.is_ok() {
            return Ok(report);
        }
        let owner = self.owner();
        let stored = owner.clone();
        let entry = entry.clone();
        let updated_by = updated_by.map(str::to_owned);
        self.in_storage(&owner, async move {
            DatabaseRules::put(&stored, &entry, position, updated_by.as_deref()).await
        })
        .await?;
        Ok(report)
    }

    /// Delete one of the owner's rules from the rules table; `false` when there was none.
    ///
    /// # Errors
    ///
    /// A database error.
    pub async fn delete_routing_rule(&self, id: &str) -> Result<bool> {
        let owner = self.owner();
        let stored = owner.clone();
        let id = id.to_owned();
        self.in_storage(
            &owner,
            async move { DatabaseRules::delete(&stored, &id).await },
        )
        .await
    }

    /// The rule set that routes exactly as the owner's current (0.2) route does: one catch-all
    /// route rule with the route's gateways and the `listed_then_configured` picker. Admin
    /// screens start from it.
    ///
    /// # Errors
    ///
    /// A settings failure.
    pub async fn export_routing_rules(&self) -> Result<RuleSet> {
        let owner = self.owner();
        let facts = self.gateway_facts(&owner).await?;
        RuleSet::builder()
            .route("current-route", |mut rule| {
                for gateway in &facts.settings_route {
                    rule = rule.gateway(gateway, |entry: RouteEntry| entry);
                }
                rule.picker(Picker::ListedThenConfigured)
                    .description("The route before rules (exported)")
            })
            .build()
    }
}

/// Register the routing admin routes under `prefix` (the service provider does this when
/// `EGYPAY_ROUTING_ADMIN_ROUTES=true`).
pub fn routes_with_prefix(router: &mut Router, prefix: &str) {
    let prefix = format!("/{}/routing", prefix.trim_matches('/'));
    router.prefix(&prefix).group(|route| {
        route.post("/simulate/{tenant?}", simulate);
        route.post("/validate/{tenant?}", validate_route);
        route.get("/rules/{tenant?}", list_rules);
        route.put("/rules/{id}/{tenant?}", put_rule);
    });
}

fn json_response(status: u16, body: &Value) -> Response {
    Response::builder()
        .status(StatusCode::from_u16(status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR))
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from(body.to_string()))
        .unwrap_or_default()
}

fn error_response(error: &Error) -> Response {
    let status = match error {
        Error::NotFound(_) => 404,
        Error::InvalidRequest(_) | Error::Config(_) => 422,
        _ => 500,
    };
    if status == 500 {
        tracing::error!(error = %error, "egypay routing admin request failed");
    }
    json_response(
        status,
        &json!({ "error": if status == 500 { "request failed".to_owned() } else { error.to_string() } }),
    )
}

fn url_scope(tenant: Option<&String>) -> Result<Scope> {
    match tenant.filter(|tenant| !tenant.is_empty()) {
        #[cfg(feature = "tenancy")]
        Some(tenant) => Ok(Scope::Tenant(tenant.clone())),
        #[cfg(not(feature = "tenancy"))]
        Some(tenant) => Err(Error::NotFound(format!("tenant `{tenant}`"))),
        None => Ok(Scope::Central),
    }
}

/// Check the gate, then run `work` with the URL's owner.
async fn admin<F>(
    action: &'static str,
    method: &Method,
    headers: &HeaderMap,
    tenant: Option<String>,
    work: F,
) -> Response
where
    F: AsyncFnOnce(Payments, String) -> Result<(u16, Value)>,
{
    let payments = match Payments::current().await {
        Ok(payments) => payments,
        Err(error) => return error_response(&error),
    };
    let request = AdminRequest {
        method: method.as_str().to_owned(),
        action,
        tenant: tenant.clone().filter(|tenant| !tenant.is_empty()),
        headers: headers
            .iter()
            .filter_map(|(name, value)| {
                value
                    .to_str()
                    .ok()
                    .map(|value| (name.as_str().to_ascii_lowercase(), value.to_owned()))
            })
            .collect(),
    };
    let actor = match payments.egypay().routing_admin_gate() {
        Some(gate) => gate(request).await,
        None => None,
    };
    let Some(actor) = actor else {
        return json_response(403, &json!({ "error": "forbidden" }));
    };
    let scope = match url_scope(tenant.as_ref()) {
        Ok(scope) => scope,
        Err(error) => return error_response(&error),
    };
    let outcome = scope
        .run(async {
            let payments = payments.scope(scope.clone());
            Box::pin(work(payments, actor)).await
        })
        .await;
    match outcome {
        Ok(Ok((status, body))) => json_response(status, &body),
        Ok(Err(error)) | Err(error) => error_response(&error),
    }
}

fn parse_body(body: &Bytes) -> Result<Value> {
    serde_json::from_slice(body)
        .map_err(|error| Error::InvalidRequest(format!("the body is not JSON: {error}")))
}

fn report_json(report: &Report) -> Value {
    json!({ "ok": report.is_ok(), "errors": report.errors, "warnings": report.warnings })
}

async fn simulate(
    Params(tenant): Params<Option<String>>,
    method: Method,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    admin(
        "simulate",
        &method,
        &headers,
        tenant,
        async |payments, _actor| {
            let context = RoutingContext::from_spec(&parse_body(&body)?)?;
            let decision: Decision = payments.simulate(&context).await?;
            Ok((200, serde_json::to_value(decision).unwrap_or(Value::Null)))
        },
    )
    .await
}

async fn validate_route(
    Params(tenant): Params<Option<String>>,
    method: Method,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    admin(
        "validate",
        &method,
        &headers,
        tenant,
        async |payments, _actor| {
            let report = if body.iter().all(u8::is_ascii_whitespace) {
                payments.validate_routing_rules().await?
            } else {
                payments.validate_rule_set(&parse_body(&body)?).await?
            };
            Ok((if report.is_ok() { 200 } else { 422 }, report_json(&report)))
        },
    )
    .await
}

async fn list_rules(
    Params(tenant): Params<Option<String>>,
    method: Method,
    headers: HeaderMap,
) -> Response {
    admin(
        "rules.list",
        &method,
        &headers,
        tenant,
        async |payments, _actor| {
            let rules: MergedRules = payments.routing_rules().await?;
            Ok((200, serde_json::to_value(rules).unwrap_or(Value::Null)))
        },
    )
    .await
}

async fn put_rule(
    Params((id, tenant)): Params<(String, Option<String>)>,
    method: Method,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    admin(
        "rules.put",
        &method,
        &headers,
        tenant,
        async |payments, actor| {
            let mut document = parse_body(&body)?;
            let position = document.get("position").and_then(Value::as_i64);
            if let Some(object) = document.as_object_mut() {
                object.remove("position");
                object.insert("id".into(), Value::String(id.clone()));
            }
            let entry: RuleEntry = serde_json::from_value(document)
                .map_err(|error| Error::InvalidRequest(format!("rule `{id}`: {error}")))?;
            let report = payments
                .put_routing_rule(&entry, position, Some(&actor))
                .await?;
            Ok((if report.is_ok() { 200 } else { 422 }, report_json(&report)))
        },
    )
    .await
}
