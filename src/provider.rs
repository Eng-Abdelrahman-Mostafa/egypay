//! The service provider.

use laravel::config::{Config, Env};
use laravel::container::{Container, Registrar};
use laravel::foundation::ServiceProvider;

use crate::config::EgypayConfig;
use crate::manager::Egypay;

/// Registers egypay: the `egypay` config section (from the environment), the [`Egypay`]
/// manager, the migrations, the `egypay:*` commands and (unless `EGYPAY_ROUTES=false`) the
/// webhook, return and status routes. With the `tenancy` feature the manager resolves
/// credentials with [`TenantCredentials`](crate::tenancy::TenantCredentials).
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
        }
    }

    /// Don't add the migrations (add [`migrations`](crate::migrations()) to your tenant
    /// migrations instead).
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
    /// [`Egypay::extend`], swap the credentials resolver.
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
        if self.migrations {
            app.migrations().add(crate::migrations::migrations());
        }
        crate::commands::register(app);
        let config = app
            .config()
            .get::<EgypayConfig>()
            .cloned()
            .unwrap_or_default();
        if self.routes && config.routes {
            let prefix = config.prefix;
            app.routing()
                .routes(move |router| crate::routes::routes_with_prefix(router, &prefix));
        }
    }
}
