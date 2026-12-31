# Releasing the .NET packages

Two packages are published together, with the same version (set once, in
`Directory.Build.props`):

| Package | Project |
|---|---|
| [`Egypay`](https://www.nuget.org/packages/Egypay) | `src/Egypay` |
| [`Egypay.AspNetCore`](https://www.nuget.org/packages/Egypay.AspNetCore) | `src/Egypay.AspNetCore` |

`Egypay.AspNetCore` depends on `Egypay` with the same version, so the core is pushed first. Each
`.nupkg` has a `.snupkg` symbol package next to it, and both are pushed with it. Builds are
deterministic, and SourceLink points the PDBs at this repository's commit.

## One-time setup

Choose one of these two. (Checked against the nuget.org documentation in December 2026:
<https://learn.microsoft.com/nuget/nuget-org/trusted-publishing> and
<https://learn.microsoft.com/nuget/create-packages/symbol-packages-snupkg>.)

- **Trusted publishing (recommended, no long-lived key).** Sign in to nuget.org, click your user
  name and open *Trusted Publishing*. Add a policy with these values:
  - **Repository Owner:** `Eng-Abdelrahman-Mostafa`
  - **Repository:** `egypay`
  - **Workflow File:** `dotnet-release.yml` (the file name only, without `.github/workflows/`)
  - **Environment:** `nuget` (the GitHub environment of the publish job), or leave it empty.

  Allow the policy to push new packages and new versions of `Egypay*`. Then add your nuget.org
  **profile name** (not your email address) to the GitHub repository as the `NUGET_USER` secret.
  It goes under Settings → Secrets and variables → Actions.

  At release time the workflow exchanges GitHub's OIDC token for a temporary API key through
  `NuGet/login`; the key is valid for one hour. Only the publish job requests the `id-token: write`
  permission this needs. A policy can start as "temporarily active" for 7 days; the first
  successful publish makes it permanent.
- **An API key.** On nuget.org, open *API Keys*, then *Create*. Choose the scope *Push new packages
  and package versions* and the glob pattern `Egypay*`. Add the key to the GitHub repository as the
  `NUGET_API_KEY` secret.

When `NUGET_USER` is set the workflow uses trusted publishing; otherwise it uses `NUGET_API_KEY`.
Without either secret, the release workflow skips with a notice instead of failing.

The workflow builds, tests and packs in a job that has no secret and no OIDC token, then pushes the
packages from a separate `publish` job in the `nuget` GitHub environment, which only downloads the
packages and pushes them. GitHub creates the environment on the first run; to require an approval
before every push, add a protection rule to it (Settings → Environments → `nuget`). The workflow runs
only on a `dotnet/vX.Y.Z` tag; started by hand on any other ref, it fails.

## Releasing a version through CI

1. Bump `<Version>` in `dotnet/Directory.Build.props` (and `EgypayInfo.Version` in
   `src/Egypay/EgypayInfo.cs`, which the conformance report quotes). Also bump
   `EgypayInfo.SpecVersion` when the implemented spec changes. Then update `CHANGELOG.md` and
   `version` in `spec/parity/dotnet.yaml`.
2. Merge to `main` with the .NET workflow green.
3. Tag and push: `git tag -a dotnet/vX.Y.Z -m ".NET X.Y.Z" && git push origin dotnet/vX.Y.Z`.
4. The `.NET release` workflow checks that the tag matches the version, builds, tests and packs,
   then pushes both packages with their symbols from the `publish` job. `--skip-duplicate` makes a re-run safe.

## Publishing by hand (the first release, or without CI)

From a clean checkout of the tag:

```sh
cd dotnet
dotnet build Egypay.slnx -c Release
dotnet test --project tests/Egypay.Tests -c Release --no-build
dotnet pack Egypay.slnx -c Release --no-build -o artifacts
# Pushing a .nupkg also pushes the .snupkg next to it.
dotnet nuget push artifacts/Egypay.0.1.0.nupkg --api-key "$NUGET_API_KEY" --source https://api.nuget.org/v3/index.json
dotnet nuget push artifacts/Egypay.AspNetCore.0.1.0.nupkg --api-key "$NUGET_API_KEY" --source https://api.nuget.org/v3/index.json
```

Check before publishing: `unzip -l artifacts/Egypay.0.1.0.nupkg` should list `lib/net10.0/Egypay.dll`,
its XML docs, `README.md`, `icon.png` and `LICENSE`. nuget.org validates new packages and indexes
symbols, which usually takes under 15 minutes.
