# Releasing the Java artifacts

Four artifacts are published together to Maven Central under the group `io.github.eng-abdelrahman-mostafa`,
with the same version:

| Artifact | Directory |
|---|---|
| `egypay-parent` (the parent POM) | `java/` |
| `egypay-core` | `java/egypay-core` |
| `egypay-spring-boot-autoconfigure` | `java/egypay-spring-boot-autoconfigure` |
| `egypay-spring-boot-starter` | `java/egypay-spring-boot-starter` |

Maven Central takes uploads through the [Sonatype Central Portal](https://central.sonatype.com) with the
`org.sonatype.central:central-publishing-maven-plugin` (configured in the `release` profile of
`java/pom.xml`, `publishingServerId` `central`, `autoPublish` true, `waitUntil` published). Central
requires, for every artifact: the POM's `name`, `description`, `url`, `licenses`, `developers` and `scm`
(already set), a `-sources.jar` and a `-javadoc.jar` (built by the `release` profile), and a GPG
signature (`.asc`) of every file (the `maven-gpg-plugin` in the `release` profile). Checksums are added
by the publishing plugin.

## One-time setup

1. **A Central Portal account.** Sign in at <https://central.sonatype.com> with the GitHub account
   `Eng-Abdelrahman-Mostafa`. Signing in with GitHub usually verifies the namespace
   `io.github.eng-abdelrahman-mostafa` automatically (Central lowercases the GitHub name).
2. **The namespace.** Open *View Namespaces*. If `io.github.eng-abdelrahman-mostafa` is not listed as
   verified:
   1. *Add Namespace* → `io.github.eng-abdelrahman-mostafa` → *Submit* (it starts as *Unverified*);
   2. copy its *Verification Key*;
   3. create a **public** GitHub repository named exactly that key under the account
      (`https://github.com/Eng-Abdelrahman-Mostafa/<verification-key>`);
   4. click *Verify Namespace* → *Confirm*; once it shows *Verified*, the repository can be deleted.
   If the account has no namespace and verification doesn't appear, write to
   central-support@sonatype.com.
3. **A user token.** In the Portal, open your account → *Generate User Token*. It gives a token
   username and a token password (not your login). Add them to the GitHub repository as the secrets
   `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD` (Settings → Secrets and variables → Actions).
4. **A signing key.** Create a GPG key and publish its public half to a key server Central checks:

   ```sh
   gpg --full-generate-key                       # RSA 4096, the owner's name and email
   gpg --list-secret-keys --keyid-format LONG    # note the key id
   gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>
   gpg --armor --export-secret-keys <KEY_ID>     # paste the whole output as GPG_PRIVATE_KEY
   ```

   Add the secrets `GPG_PRIVATE_KEY` (the ASCII-armored secret key) and `GPG_PASSPHRASE`.

Without the token and the key the release workflow skips with a notice instead of failing.

The workflow runs the tests in a job that has no secret. Signing and the upload happen in a separate
`publish` job in the `maven-central` GitHub environment, from a fresh checkout of the tag with no
restored Maven cache; the token and the passphrase are given to that one step only. GitHub creates the
environment on the first run; to require an approval before every upload, add a protection rule to it
(Settings → Environments → `maven-central`). The workflow runs only on a `java/vX.Y.Z` tag; started by
hand on any other ref, it fails.

## Releasing a version through CI

1. Set the version in every `java/**/pom.xml` (`./mvnw versions:set -DnewVersion=X.Y.Z
   -DgenerateBackupPoms=false`), `Egypay.VERSION` in `egypay-core`, `spec/parity/java.yaml`, and update
   `java/CHANGELOG.md`.
2. Merge to `main` with the Java workflow green.
3. Tag and push: `git tag -a java/vX.Y.Z -m "Java X.Y.Z" && git push origin java/vX.Y.Z`.
4. The `Java release` workflow checks that the tag matches the project version, runs the tests on
   SQLite, then (in the `publish` job) signs every artifact and uploads them to the Central Portal, then waits until Central has
   published them (this can take a while; the deployment is visible under *Deployments* in the Portal).
   A version that is already on Central can't be uploaded again: Central versions are immutable.

## Publishing by hand (the first release, or without CI)

With the token in `~/.m2/settings.xml`:

```xml
<settings>
  <servers>
    <server>
      <id>central</id>
      <username><!-- token username --></username>
      <password><!-- token password --></password>
    </server>
  </servers>
</settings>
```

from a clean checkout of the tag:

```sh
cd java
./mvnw -Prelease deploy          # asks for the GPG passphrase (or set MAVEN_GPG_PASSPHRASE)
```

To upload without publishing (and review the deployment in the Portal first), set `autoPublish` to
`false` (and `waitUntil` to `validated`) in the `release` profile, then press *Publish* on the deployment
page.

Check before publishing: `./mvnw -Prelease -Dgpg.skip -DskipTests verify` builds every jar,
`-sources.jar` and `-javadoc.jar` under each module's `target/`.
