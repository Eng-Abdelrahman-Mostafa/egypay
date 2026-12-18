//! The service provider.

use laravel::config::{Config, Env};
use laravel::container::{Container, Registrar};
use laravel::foundation::ServiceProvider;

use crate::config::EgypayConfig;
use crate::manager::Egypay;
use crate::overrides::{SettingsProvider, SettingsProviders};

/// Registers egypay: the `egypay` config section (from the environment), the [`Egypay`]
/// manager, the migrations, the `egypay:*` commands and (unless `EGYPAY_ROUTES=false`) the
/// webhook, callback, return and status routes. With the `tenancy` feature the manager resolves
/// credentials with [`TenantCredentials`](crate::tenancy::TenantCredentials).
///
/// The provider adds [`migrations::central`](crate::migrations::central) to the application's
/// migrations. Where payment rows are read and written is
/// [`Storage`](crate::config::Storage) (`EGYPAY_STORAGE`): `central` (the default) keeps every
/// owner's rows in the central database, `scoped` keeps each owner's rows on its own connection
/// (then add [`migrations::tenant`](crate::migrations::tenant) to the tenant migrations; see
/// [`migrations`](crate::migrations) for every layout).
///
/// ```no_run
/// # fn configure(app: laravel::foundation::ApplicationBuilder) -> laravel::foundation::ApplicationBuilder {
/// app.with_providers(|providers| {
///     providers.add(egypay::EgypayServiceProvider::new());
/// })
/// # }
/// ```
#[derive(Debug, Clone)]
pub struct EgypayServiceProvider {
    migrations: bool,
    routes: bool,
    configure: Option<fn(&Egypay)>,
    settings: Option<SettingsProviders>,
}

impl Default for EgypayServiceProvider {
    fn default() -> Self {
        Self::new()
    }
}

impl EgypayServiceProvider {
    /// The provider with migrations and routes.
    #[must_use]
    pub const fn new() -> Self {
        Self {
            migrations: true,
            routes: true,
            configure: None,
            settings: None,
        }
    }

    /// Add a [settings provider](crate::overrides) for
    /// [`EgypaySettings`](crate::settings::EgypaySettings) (group `egypay`: route, default,
    /// per-gateway availability); later ones win. Without any, the defaults are used
    /// ([`SettingsProviders::defaults`]: the tenant's `data.egypay` with the `tenancy` feature).
    #[must_use]
    pub fn settings(mut self, provider: impl SettingsProvider) -> Self {
        self.settings = Some(self.settings.take().unwrap_or_default().with(provider));
        self
    }

    /// Don't add the migrations to the central ones (with a database per tenant, when only
    /// tenants take payments: add [`migrations::tenant`](crate::migrations::tenant) to the tenant
    /// migrations instead). Unless `EGYPAY_STORAGE` is set, this also selects
    /// [`Storage::Scoped`](crate::config::Storage::Scoped), as 0.1 did.
    #[must_use]
    pub const fn without_migrations(mut self) -> Self {
        self.migrations = false;
        self
    }

    /// Don't register the routes (call [`routes`](crate::routes()) yourself).
    #[must_use]
    pub const fn without_routes(mut self) -> Self {
        self.routes = false;
        self
    }

    /// Configure the manager when it is built: register custom drivers with
    /// [`Egypay::extend`], swap the credentials resolver, set fee rules.
    #[must_use]
    pub const fn configure(mut self, configure: fn(&Egypay)) -> Self {
        self.configure = Some(configure);
        self
    }
}

impl ServiceProvider for EgypayServiceProvider {
    fn config(&self, config: &mut Config, env: &Env) {
        if config.get::<EgypayConfig>().is_none() {
            config.set(EgypayConfig::from_env(env));
        }
        if env
            .get::<String>("EGYPAY_DB_CONNECTION")
            .is_some_and(|value| !value.is_empty())
        {
            tracing::warn!(
                "EGYPAY_DB_CONNECTION is no longer read (egypay 0.2): payment rows follow \
                 EGYPAY_STORAGE (central or scoped); see the upgrade guide"
            );
        }
        // 0.1 compatibility: without the central migrations the tables were created per tenant
        // and egypay followed the tenant connection. Keep that unless EGYPAY_STORAGE says.
        if !self.migrations
            && env
                .get::<String>("EGYPAY_STORAGE")
                .is_none_or(|value| value.is_empty())
        {
            config.section_mut::<EgypayConfig>().storage = crate::config::Storage::Scoped;
        }
    }

    fn register(&self, app: &mut Registrar) {
        let configure = self.configure;
        app.singleton(move |container: Container| async move {
            let config = container.config().section::<EgypayConfig>().clone();
            let egypay = Egypay::new(config);
            #[cfg(feature = "tenancy")]
            egypay.resolve_credentials_with(crate::tenancy::TenantCredentials::new());
            if let Some(configure) = configure {
                configure(&egypay);
            }
            Ok(egypay)
        });
        let settings = self
            .settings
            .clone()
            .unwrap_or_else(SettingsProviders::defaults);
        app.singleton(move |_container: Container| {
            let settings = settings.clone();
            async move { Ok(settings) }
        });
        if self.migrations {
            app.migrations().add(crate::migrations::central());
        }
        crate::commands::register(app);
        let config = app
            .config()
            .get::<EgypayConfig>()
            .cloned()
            .unwrap_or_default();
        if self.routes && config.routes {
            let prefix = config.prefix.clone();
            app.routing()
                .routes(move |router| crate::routes::routes_with_prefix(router, &prefix));
        }
        if self.routes && config.routing.admin_routes {
            let prefix = config.prefix;
            app.routing().routes(move |router| {
                crate::routing_admin::routes_with_prefix(router, &prefix);
            });
        }
    }
}
