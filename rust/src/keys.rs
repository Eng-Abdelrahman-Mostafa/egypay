//! Keys a driver fetches to verify webhooks (PayPal's signing certificates).
//!
//! The driver decides **which** URL may be fetched (PayPal: `https`, an allow-listed PayPal
//! host, the certificate path) before it asks the store; the store only fetches and caches.
//! [`HttpKeyStore`] is the default. Tests and offline environments register a
//! [`StaticKeyStore`] with [`Egypay::set_key_store`](crate::Egypay::set_key_store): it answers
//! from memory for the same allow-listed URLs, so no check is skipped.

use std::collections::BTreeMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use async_trait::async_trait;

use crate::error::{Error, Result};

/// A source of verification keys by URL.
#[async_trait]
pub trait KeyStore: Send + Sync {
    /// The bytes at `url` (a PEM certificate). The caller has already checked the URL.
    ///
    /// # Errors
    ///
    /// [`Error::Http`] when it can't be fetched: the webhook answers 503 so the provider
    /// retries; it is never accepted unverified.
    async fn fetch(&self, driver: &str, url: &str) -> Result<Vec<u8>>;
}

/// Fetches over HTTPS without following redirects, caches each URL for a day, and makes at most
/// ten uncached fetches a minute (a flood of forged certificate URLs can't turn the webhook
/// endpoint into a fetcher).
#[derive(Debug)]
pub struct HttpKeyStore {
    cache: Mutex<BTreeMap<String, (Instant, Vec<u8>)>>,
    fetches: Mutex<Vec<Instant>>,
    ttl: Duration,
    per_minute: usize,
}

impl Default for HttpKeyStore {
    fn default() -> Self {
        Self {
            cache: Mutex::new(BTreeMap::new()),
            fetches: Mutex::new(Vec::new()),
            ttl: Duration::from_secs(24 * 3600),
            per_minute: 10,
        }
    }
}

impl HttpKeyStore {
    /// The default store.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    fn cached(&self, url: &str) -> Option<Vec<u8>> {
        let cache = self
            .cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        cache
            .get(url)
            .filter(|(at, _)| at.elapsed() < self.ttl)
            .map(|(_, bytes)| bytes.clone())
    }

    fn allow_fetch(&self) -> bool {
        let mut fetches = self
            .fetches
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        fetches.retain(|at| at.elapsed() < Duration::from_secs(60));
        if fetches.len() >= self.per_minute {
            return false;
        }
        fetches.push(Instant::now());
        true
    }
}

#[async_trait]
impl KeyStore for HttpKeyStore {
    async fn fetch(&self, driver: &str, url: &str) -> Result<Vec<u8>> {
        if let Some(bytes) = self.cached(url) {
            return Ok(bytes);
        }
        let unavailable = |message: String| Error::Http {
            driver: driver.to_owned(),
            message,
            connected: false,
            timeout: false,
        };
        if !url.starts_with("https://") {
            return Err(unavailable("key URLs must be https".into()));
        }
        if !self.allow_fetch() {
            return Err(unavailable("too many key fetches; retry later".into()));
        }
        let response = laravel::http::client::get(url)
            .timeout(laravel::time::ToSpan::seconds(10))
            .configure_transport(|transport| {
                transport.redirect(laravel::http::client::reqwest::redirect::Policy::none())
            })
            .send()
            .await
            .map_err(|error| {
                unavailable(format!("fetching the signing certificate failed: {error}"))
            })?;
        if !response.successful() {
            return Err(unavailable(format!(
                "fetching the signing certificate answered {}",
                response.status()
            )));
        }
        let bytes = response.bytes();
        if bytes.len() > 64 * 1024 {
            return Err(unavailable("the signing certificate is too large".into()));
        }
        let bytes = bytes.to_vec();
        self.cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .insert(url.to_owned(), (Instant::now(), bytes.clone()));
        Ok(bytes)
    }
}

/// Keys held in memory, by URL (tests, air-gapped deployments, pinned certificates).
#[derive(Debug, Clone, Default)]
pub struct StaticKeyStore {
    keys: BTreeMap<String, Vec<u8>>,
}

impl StaticKeyStore {
    /// No keys.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Serve `bytes` for `url`.
    #[must_use]
    pub fn with(mut self, url: impl Into<String>, bytes: impl Into<Vec<u8>>) -> Self {
        self.keys.insert(url.into(), bytes.into());
        self
    }
}

#[async_trait]
impl KeyStore for StaticKeyStore {
    async fn fetch(&self, driver: &str, url: &str) -> Result<Vec<u8>> {
        self.keys.get(url).cloned().ok_or_else(|| Error::Http {
            driver: driver.to_owned(),
            message: format!("no key for {url}"),
            connected: false,
            timeout: false,
        })
    }
}
