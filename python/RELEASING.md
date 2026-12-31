# Releasing the Python packages

Three packages are published together, with the same version:

| Package | Directory | Import |
|---|---|---|
| [`egypay`](https://pypi.org/project/egypay/) | `packages/egypay` | `egypay` |
| [`egypay-django`](https://pypi.org/project/egypay-django/) | `packages/egypay-django` | `egypay_django` |
| [`egypay-fastapi`](https://pypi.org/project/egypay-fastapi/) | `packages/egypay-fastapi` | `egypay_fastapi` |

The adapters pin `egypay` to the same version (`egypay==X.Y.Z`), so the three always go out together.
The release workflow is [`.github/workflows/python-release.yml`](../.github/workflows/python-release.yml):
on a `python/vX.Y.Z` tag it builds an sdist and a wheel of each package, runs `twine check`, and
publishes only when publishing is turned on (below). Until then it skips the publish job with a
notice, so a tag never fails because of missing credentials. The build job has no secret and no
OIDC token; only the publish jobs do. The workflow runs only on a `python/vX.Y.Z` tag; started by
hand on any other ref, it fails.

## One-time setup (Trusted Publishing, recommended)

PyPI's Trusted Publishing lets the workflow publish with a short-lived OIDC token, so no API token
is stored anywhere. The three names are new on PyPI, so each one is registered as a *pending
publisher* first:

1. Create a PyPI account (and turn on two-factor authentication, which PyPI requires) for the owner.
2. On pypi.org, open **Your account → Publishing** (the account page, not a project page, because
   the projects don't exist yet) and add a **GitHub** pending publisher **three times**, once per
   package, with:

   | Field | Value |
   |---|---|
   | PyPI project name | `egypay`, then `egypay-django`, then `egypay-fastapi` |
   | Owner | `Eng-Abdelrahman-Mostafa` |
   | Repository name | `egypay` |
   | Workflow name | `python-release.yml` |
   | Environment name | `pypi-egypay`, then `pypi-egypay-django`, then `pypi-egypay-fastapi` (the same as the project name, prefixed with `pypi-`) |

   Each package publishes from its own job in its own GitHub environment, so the OIDC token of
   each job matches exactly one publisher; that is why the environment names differ. A pending
   publisher does not reserve the name: if someone else registers it first, the pending
   publisher is invalidated. Publish soon after adding them. The first successful publish turns each
   pending publisher into a normal trusted publisher of that project.
3. In the GitHub repository, **Settings → Environments → New environment**, three times:
   `pypi-egypay`, `pypi-egypay-django` and `pypi-egypay-fastapi`. Adding a required reviewer there
   makes every publish wait for a manual approval (optional).
4. **Settings → Secrets and variables → Actions → Variables → New repository variable**:
   `PYPI_TRUSTED_PUBLISHING` = `true`. This is the switch the workflow checks.

Trusted Publishing also attaches Sigstore attestations to the files by default.

### Alternative: an API token

Instead of steps 2 and 4, create an API token on PyPI (account-wide for the first upload, since the
projects don't exist yet; replace it by project-scoped tokens afterwards) and add it as the
`PYPI_API_TOKEN` repository secret. The workflow uses the token whenever that secret is set.

## Releasing a version through CI

1. Bump `version` in the three `packages/*/pyproject.toml` files, the adapters' `egypay==X.Y.Z`
   dependency, `__version__` in `packages/egypay/src/egypay/__init__.py` and the other two
   `__init__.py` files, and the report version in the conformance runner; update
   `packages/*/CHANGELOG.md`; run `uv lock` in `python/`.
2. Merge to `main` with the Python workflow green.
3. Tag and push: `git tag -a python/vX.Y.Z -m "Python X.Y.Z" && git push origin python/vX.Y.Z`.
4. The `Python release` workflow checks that the tag matches every package version, builds,
   checks and publishes the three packages one after another, the core first. PyPI never accepts
   the same file twice, so re-running only the failed publish job of a partial release is fine,
   but a release whose files must change needs a new version.

## Publishing by hand (without CI)

From a clean checkout of the tag:

```sh
cd python
for pkg in egypay egypay-django egypay-fastapi; do uv build --package "$pkg" --out-dir dist; done
uvx twine check --strict dist/*
uvx twine upload dist/*          # asks for an API token (user name __token__)
```

Check before publishing: `unzip -l dist/egypay-X.Y.Z-py3-none-any.whl` lists the package, its
`fixtures/` and `data/` copies, `py.typed` and the license.
