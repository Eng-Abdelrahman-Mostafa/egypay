//! Provider HTTP calls through the framework's client (so `laravel::http::client::fake()`
//! answers them in tests), with timeouts, retries for read-only calls, typed errors and
//! redaction.

use laravel::http::client::{self, Backoff, PendingRequest};
use laravel::time::ToSpan;
use serde_json::Value;

use crate::config::DriverConfig;
use crate::error::{Error, Result};
use crate::secret::{redact_text, redacted};

/// A provider response: status and body (JSON when it parses, else a JSON string of the text).
#[derive(Debug, Clone)]
pub struct HttpResponse {
    /// HTTP status.
    pub status: u16,
    /// The body as JSON (or `Value::String` with the text).
    pub body: Value,
    /// The raw body text.
    pub text: String,
}

impl HttpResponse {
    /// Whether the status is 2xx.
    #[must_use]
    pub const fn successful(&self) -> bool {
        self.status >= 200 && self.status < 300
    }
}

/// Whether a connection error certainly happened before the request left: the connection was
/// refused, the host name didn't resolve, or a test faked a failed connection. Anything else
/// (a timeout, a reset, a TLS or protocol error) may have happened after the provider received
/// the request.
fn never_connected(error: &client::ConnectionError) -> bool {
    if error.is_timeout() {
        return false;
    }
    if error.to_string().ends_with("the connection failed (faked)") {
        return true;
    }
    let mut source: Option<&(dyn std::error::Error + 'static)> = std::error::Error::source(error);
    while let Some(cause) = source {
        if let Some(io) = cause.downcast_ref::<std::io::Error>()
            && io.kind() == std::io::ErrorKind::ConnectionRefused
        {
            return true;
        }
        if cause.to_string().starts_with("dns error") {
            return true;
        }
        source = cause.source();
    }
    false
}

/// A call builder bound to one driver config.
#[derive(Debug, Clone)]
pub struct Http<'a> {
    driver: &'a str,
    config: &'a DriverConfig,
    timeout_seconds: u64,
}

impl<'a> Http<'a> {
    /// Calls for `config`, timing out after the configured `EGYPAY_HTTP_TIMEOUT`.
    #[must_use]
    pub fn new(config: &'a DriverConfig) -> Self {
        let timeout_seconds = laravel::context::Context::current()
            .and_then(|_| {
                laravel::config()
                    .get::<crate::config::EgypayConfig>()
                    .map(|config| config.http_timeout_seconds)
            })
            .unwrap_or(30);
        Self {
            driver: &config.name,
            config,
            timeout_seconds,
        }
    }

    /// Redact the driver's secrets out of a JSON value.
    #[must_use]
    pub fn redact(&self, value: &Value) -> Value {
        redacted(value, &self.config.secret_values())
    }

    fn prepare(&self, request: PendingRequest, headers: &[(&str, String)]) -> PendingRequest {
        let seconds = i64::try_from(self.timeout_seconds).unwrap_or(30);
        let mut request = request
            .accept_json()
            .user_agent("egypay/0.1")
            .timeout(seconds.seconds());
        for (name, value) in headers {
            request = request.header(name, value);
        }
        request
    }

    async fn send(&self, request: PendingRequest, read_only: bool) -> Result<HttpResponse> {
        let request = if read_only {
            request
                .retry(3, Backoff::exponential(200.milliseconds()))
                .retry_when(|error, _| match error {
                    client::Error::Connection(_) => true,
                    client::Error::Status(response) => response.server_error(),
                    _ => false,
                })
        } else {
            request
        };
        let secrets = self.config.secret_values();
        match request.send().await {
            Ok(response) => Ok(convert(&response)),
            Err(client::Error::Status(response)) => Ok(convert(&response)),
            Err(client::Error::Connection(error)) => Err(Error::Http {
                driver: self.driver.to_owned(),
                timeout: error.is_timeout(),
                connected: !never_connected(&error),
                message: redact_text(&error.to_string(), &secrets),
            }),
            Err(error) => Err(Error::Http {
                driver: self.driver.to_owned(),
                timeout: false,
                connected: true,
                message: redact_text(&error.to_string(), &secrets),
            }),
        }
    }

    /// `POST` a JSON body.
    ///
    /// # Errors
    ///
    /// [`Error::Http`] when the provider can't be reached.
    pub async fn post_json(
        &self,
        url: &str,
        headers: &[(&str, String)],
        body: &Value,
    ) -> Result<HttpResponse> {
        self.send(self.prepare(client::post(url), headers).json(body), false)
            .await
    }

    /// `POST` exact bytes as JSON (for providers that sign the body as sent).
    ///
    /// # Errors
    ///
    /// [`Error::Http`] when the provider can't be reached.
    pub async fn post_raw_json(
        &self,
        url: &str,
        headers: &[(&str, String)],
        body: String,
        read_only: bool,
    ) -> Result<HttpResponse> {
        self.send(
            self.prepare(client::post(url), headers)
                .body(body, "application/json"),
            read_only,
        )
        .await
    }

    /// `POST` a form-encoded body (`application/x-www-form-urlencoded`).
    ///
    /// # Errors
    ///
    /// [`Error::Http`] when the provider can't be reached.
    pub async fn post_form(
        &self,
        url: &str,
        headers: &[(&str, String)],
        form: &[(String, String)],
    ) -> Result<HttpResponse> {
        self.send(self.prepare(client::post(url), headers).form(form), false)
            .await
    }

    /// `PUT` a JSON body.
    ///
    /// # Errors
    ///
    /// [`Error::Http`] when the provider can't be reached.
    pub async fn put_json(
        &self,
        url: &str,
        headers: &[(&str, String)],
        body: &Value,
    ) -> Result<HttpResponse> {
        self.send(self.prepare(client::put(url), headers).json(body), false)
            .await
    }

    /// `GET`, retried on connection errors and 5xx.
    ///
    /// # Errors
    ///
    /// [`Error::Http`] when the provider can't be reached.
    pub async fn get(
        &self,
        url: &str,
        headers: &[(&str, String)],
        query: &[(&str, String)],
    ) -> Result<HttpResponse> {
        let mut request = self.prepare(client::get(url), headers);
        if !query.is_empty() {
            request = request.query(query);
        }
        self.send(request, true).await
    }

    /// `POST` JSON for a read-only call (an inquiry), retried on connection errors and 5xx.
    ///
    /// # Errors
    ///
    /// [`Error::Http`] when the provider can't be reached.
    pub async fn post_json_read_only(
        &self,
        url: &str,
        headers: &[(&str, String)],
        body: &Value,
    ) -> Result<HttpResponse> {
        self.send(self.prepare(client::post(url), headers).json(body), true)
            .await
    }

    /// The response if 2xx, else [`Error::Provider`] with the code and message `extract` finds.
    ///
    /// # Errors
    ///
    /// [`Error::Provider`] for a non-2xx response.
    pub fn ensure(
        &self,
        response: HttpResponse,
        extract: impl Fn(&Value) -> (Option<String>, Option<String>),
    ) -> Result<HttpResponse> {
        if response.successful() {
            return Ok(response);
        }
        Err(self.provider_error(&response, extract))
    }

    /// Build an [`Error::Provider`] from a response.
    #[must_use]
    pub fn provider_error(
        &self,
        response: &HttpResponse,
        extract: impl Fn(&Value) -> (Option<String>, Option<String>),
    ) -> Error {
        let (code, message) = extract(&response.body);
        let secrets = self.config.secret_values();
        let message = message.unwrap_or_else(|| {
            let mut text = response.text.chars().take(300).collect::<String>();
            if text.is_empty() {
                text = format!("HTTP {}", response.status);
            }
            text
        });
        Error::Provider {
            driver: self.driver.to_owned(),
            status: Some(response.status),
            code,
            message: redact_text(&message, &secrets),
        }
    }
}

fn convert(response: &client::Response) -> HttpResponse {
    let text = response.text().into_owned();
    let body = serde_json::from_str(&text).unwrap_or_else(|_| Value::String(text.clone()));
    HttpResponse {
        status: response.status().as_u16(),
        body,
        text,
    }
}

/// A JSON field as a string (strings as-is, numbers as text).
#[must_use]
pub fn text(value: &Value, pointer: &str) -> Option<String> {
    match value.pointer(pointer)? {
        Value::String(text) if !text.is_empty() => Some(text.clone()),
        Value::Number(number) => Some(number.to_string()),
        Value::Bool(flag) => Some(flag.to_string()),
        _ => None,
    }
}

/// The first of several pointers that has a value.
#[must_use]
pub fn first_text(value: &Value, pointers: &[&str]) -> Option<String> {
    pointers.iter().find_map(|pointer| text(value, pointer))
}
