using Egypay.Gateway;
using Egypay.Settings;

namespace Egypay;

/// <summary>The settings providers: per-owner settings (egypay's own group and any other).</summary>
public sealed partial class EgypayManager
{
    private readonly object _settingsLock = new();
    private ISettingsProvider[] _settingsProviders = [];

    /// <summary>
    /// Where per-owner settings come from (the settings table, the environment, code…), in order:
    /// a later provider wins over an earlier one. Without any, the configuration stands (with
    /// tenancy: each tenant's own data).
    /// </summary>
    public EgypayManager SetSettingsProviders(params ISettingsProvider[] providers)
    {
        lock (_settingsLock)
        {
            _settingsProviders = [.. providers];
        }
        return this;
    }

    /// <summary>
    /// The registered settings providers. An application that registers none gets the defaults:
    /// with tenancy, each tenant's own data (<see cref="TenantDataSettings"/>); nothing otherwise.
    /// </summary>
    public IReadOnlyList<ISettingsProvider> SettingsProviders()
    {
        ISettingsProvider[] providers;
        lock (_settingsLock)
        {
            providers = _settingsProviders;
        }
        if (providers.Length == 0 && _tenants is not null)
        {
            return [new TenantDataSettings(this)];
        }
        return [.. providers];
    }

    /// <summary>Owner's egypay settings (group <see cref="EgypaySettings.Group"/>), null when no settings provider is registered.</summary>
    public async Task<EgypaySettings?> OwnerSettingsAsync(string owner, Ctx? ctx = null)
    {
        var providers = SettingsProviders();
        if (providers.Count == 0)
        {
            return null;
        }
        var merged = await EgypaySettings.ResolveAsync(Bind(ctx), providers, owner, EgypaySettings.Group);
        return EgypaySettings.FromMap(owner, Config, merged);
    }

    /// <summary>The default owner settings: the settings providers' egypay group applied to each gateway's config.</summary>
    private sealed class ProviderOwnerSettings(EgypayManager manager) : IOwnerSettings
    {
        public async Task<DriverConfig?> ApplyAsync(Ctx ctx, string owner, DriverConfig config)
        {
            if (await manager.OwnerSettingsAsync(owner, ctx) is not { } settings)
            {
                return null;
            }
            settings.Apply(config);
            return config;
        }
    }
}
