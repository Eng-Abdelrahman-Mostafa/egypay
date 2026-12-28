namespace Egypay.Gateway;

/// <summary>Which owner's payments an API call acts on: the current one, central, or a tenant (R57).</summary>
public sealed record Scope
{
    /// <summary>The owner key of central rows (<c>tenant_id = ''</c>).</summary>
    public const string CentralOwner = "";

    private Scope(ScopeKind kind, string tenant = "")
    {
        Kind = kind;
        Tenant = tenant;
    }

    public ScopeKind Kind { get; }

    /// <summary>The tenant id (empty unless <see cref="Kind"/> is <see cref="ScopeKind.Tenant"/>).</summary>
    public string Tenant { get; }

    public static readonly Scope Current = new(ScopeKind.Current);

    public static readonly Scope Central = new(ScopeKind.Central);

    public static Scope ForTenant(string id) => new(ScopeKind.Tenant, id);

    /// <summary>Parse <c>central</c>, <c>current</c> (or empty) or <c>tenant:&lt;id&gt;</c>.</summary>
    public static Scope Parse(string value)
    {
        var v = value.Trim();
        if (v == "central")
        {
            return Central;
        }
        if (v is "current" or "")
        {
            return Current;
        }
        if (v.StartsWith("tenant:", StringComparison.Ordinal) && v[7..].Trim().Length > 0)
        {
            return ForTenant(v[7..].Trim());
        }
        throw Errors.Config($"unknown scope `{v}` (central, current or tenant:<id>)");
    }

    public bool IsCurrent => Kind == ScopeKind.Current;

    public bool IsCentral => Kind == ScopeKind.Central;

    /// <summary>The tenant id, when this is a tenant scope.</summary>
    public string? TenantId => Kind == ScopeKind.Tenant ? Tenant : null;

    public override string ToString() => Kind switch
    {
        ScopeKind.Tenant => "tenant:" + Tenant,
        ScopeKind.Central => "central",
        _ => "current",
    };
}

/// <summary>The kinds of scope.</summary>
public enum ScopeKind
{
    Current,
    Central,
    Tenant,
}
