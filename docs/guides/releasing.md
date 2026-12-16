# Releasing

For maintainers. Releases go to Maven Central through the Central Portal, under the namespace `uk.appsthatmatter`.

## Once

1. **Verify the namespace.** In the [Central Portal](https://central.sonatype.com), add the namespace `uk.appsthatmatter` and prove control of `appsthatmatter.uk` with the DNS TXT record it asks for.
2. **Create a signing key**, and publish its public part to a key server:
   ```sh
   gpg --quick-generate-key "LangBraid releases" rsa4096 sign 3y
   gpg --keyserver keyserver.ubuntu.com --send-keys <key ID>
   ```
3. **Create a Portal user token**, and save it in `~/.m2/settings.xml`:
   ```xml
   <servers>
       <server>
           <id>central</id>
           <username>token user</username>
           <password>token password</password>
       </server>
   </servers>
   ```
4. **For releases from GitHub Actions,** add these repository secrets: `CENTRAL_USERNAME` and `CENTRAL_PASSWORD` (the token), `GPG_PRIVATE_KEY` (from `gpg --armor --export-secret-keys <key ID>`) and `GPG_PASSPHRASE`. The workflow runs in the `release` environment, so you can require a reviewer there before it uploads.

## Each release, from GitHub

1. Check the [release criteria](../design/PLAN-v0.1.0.md#release-criteria) and the provider cassettes, as in step 1 below.
2. In the Actions tab, open **Prepare release** and press **Run workflow**. Enter the version, for example `0.1.0`, and the next development version, for example `0.1.1-SNAPSHOT`.

   The workflow sets the version in every POM and the README badge, sets `project.build.outputTimestamp`, builds and tests, commits, and pushes the tag `0.1.0`. It then runs the `Release` workflow, which uploads to the Central Portal and creates the GitHub release with generated notes. The release commit is reachable only from its tag, because `main` doesn't accept pushes from Actions. The next development version is pushed to a branch `release/next-…`, with a pull request into `main` if **Settings > Actions > General > Allow GitHub Actions to create and approve pull requests** is on.
3. In the Central Portal, check the deployment and press **Publish**, then merge the next-version pull request.

## Each release, by hand

1. Check the [release criteria](../design/PLAN-v0.1.0.md#release-criteria), and run the live provider tests (`-Dlangbraid.cassettes=record` for each provider module) if their cassettes are out of date.
2. Set the version everywhere, including the BOM, which has no parent:
   ```sh
   mvn versions:set -DnewVersion=0.1.0 -DprocessAllModules=true -DgenerateBackupPoms=false
   ```
   Also update the version in the README badge and the quickstart, and set `project.build.outputTimestamp` in the parent POM to the release time. The timestamp is written into every jar, so anyone can rebuild the tag and get the same bytes.
3. Commit, tag `0.1.0` and push the tag. The `Release` workflow builds, tests, signs and uploads every module except the examples. To release from your own machine instead:
   ```sh
   MAVEN_GPG_PASSPHRASE=... mvn -P release deploy
   ```
4. In the Central Portal, check the deployment and press **Publish**. Uploads are not published automatically (`autoPublish` is off), so a mistake can still be dropped.
5. Set the next snapshot version with the same `versions:set` command, for example `0.1.1-SNAPSHOT`, and commit.

## What is published

`langbraid` (the parent POM), `langbraid-bom`, `langbraid-core`, `langbraid-test`, `langbraid-anthropic`, `langbraid-openai`, `langbraid-gemini`, `langbraid-ollama`, `langbraid-huggingface`, `langbraid-postgres` and `langbraid-otel`, each with sources, Javadoc and signatures. Javadoc leaves out `internal` packages, which are not public API.

Each jar names its module in its manifest (`Automatic-Module-Name`), which is its root package, for example `uk.appsthatmatter.langbraid.core`. Applications on the module path can `requires` that name. The jars have no `module-info.java` because the OpenAI SDK has no stable module name. As a result, the module system doesn't hide the `internal` packages: they are not public API only by convention, as each module's root package documentation says.
