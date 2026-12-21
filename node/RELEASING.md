# Releasing the Node packages

Three packages are published together, with the same version:

| Package | Directory |
|---|---|
| [`@eng-abdelrahman-mostafa/egypay`](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay) | `packages/egypay` |
| [`@eng-abdelrahman-mostafa/egypay-adonis`](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay-adonis) | `packages/egypay-adonis` |
| [`@eng-abdelrahman-mostafa/egypay-nestjs`](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay-nestjs) | `packages/egypay-nestjs` |

The adapters depend on `@eng-abdelrahman-mostafa/egypay` with a caret range, so it is always published first.

## One-time setup

Pick one of these:

- **An npm token.** On npmjs.com, create an *Automation* (or granular, publish-enabled) access
  token for the account that will own the packages, then add it to the GitHub repository as the
  `NPM_TOKEN` secret (Settings → Secrets and variables → Actions → New repository secret).
- **Trusted publishing.** After the first manual publish (below), open each package's settings on
  npmjs.com → *Trusted publishing* → add GitHub Actions with this repository and the workflow file
  `node-release.yml`. The workflow already requests the `id-token: write` permission it needs.
  (It still checks for `NPM_TOKEN` before publishing; with trusted publishing only, set
  `NPM_TOKEN` to any non-empty value or remove that check.)

Without either, the release workflow skips with a notice instead of failing.

## Releasing a version through CI

1. Bump `version` in the three `packages/*/package.json` files (and the adapters' `@eng-abdelrahman-mostafa/egypay`
   dependency range when the minor changes), update `packages/*/CHANGELOG.md`, then run
   `npm install` in `node/` so `package-lock.json` follows.
2. Merge to `main` with the Node workflow green.
3. Tag and push: `git tag -a node/vX.Y.Z -m "Node X.Y.Z" && git push origin node/vX.Y.Z`.
4. The `Node release` workflow builds, tests and publishes the three packages with provenance.
   A version already on npm is skipped, so re-running the workflow is safe.

## Publishing by hand (the first release, or without CI)

From a clean checkout of the tag:

```sh
cd node
npm ci
npm run build
npm test --workspace packages/egypay
npm login                                   # once, as the owning npm account
npm publish --workspace packages/egypay --access public
npm publish --workspace packages/egypay-adonis --access public
npm publish --workspace packages/egypay-nestjs --access public
```

`--provenance` only works from CI, so a manual publish goes out without it.

Check before publishing: `npm pack --workspaces --dry-run` lists every file that would ship
(`dist/`, `data/`, `fixtures/`, `LICENSE`, `README.md`, `CHANGELOG.md`, `package.json`).
