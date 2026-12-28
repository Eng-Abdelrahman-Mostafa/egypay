package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.settings.CredentialMap;
import io.github.engabdelrahmanmostafa.egypay.settings.Credentials;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import io.github.engabdelrahmanmostafa.egypay.settings.Provider;

/**
 * Resolves each owner's gateway configs from settings groups (see {@link Credentials}); the
 * configuration supplies each gateway's driver, mode and common options.
 */
public final class SettingsCredentials implements CredentialsResolver {
  private final Credentials credentials;

  /** A resolver reading credentials through provider (normally a {@link DatabaseSettings}). */
  public SettingsCredentials(Provider provider) {
    this.credentials = new Credentials(provider);
  }

  /** Map gateway name to its settings group. */
  public SettingsCredentials map(String name, CredentialMap m) {
    credentials.map(name, m);
    return this;
  }

  /** The encrypter of encrypted settings values. */
  public SettingsCredentials withCrypt(Crypt c) {
    credentials.withCrypt(c);
    return this;
  }

  /** Tenants without their own values inherit the central values. */
  public SettingsCredentials inheritCentral(boolean inherit) {
    credentials.inheritCentral(inherit);
    return this;
  }

  /** A gateway without a map uses the configuration's config. */
  public SettingsCredentials unmappedFromConfig(boolean fallback) {
    credentials.unmappedFromConfig(fallback);
    return this;
  }

  /** The underlying credentials reader. */
  public Credentials credentials() {
    return credentials;
  }

  @Override
  public DriverConfig resolve(Ctx ctx, String owner, String name, Config base) {
    return credentials.read(ctx, owner, name, base::driver);
  }
}
