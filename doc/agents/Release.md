# Release process

Agent-facing summary. [RELEASING.md](../../RELEASING.md) is the complete reference and wins on any
detail this page omits.

## Releases are per-plane

The repo releases in **planes**, each with its own tag shape, version line and publish set — a
parser-only change re-ships ~1 MiB and does not re-publish the shell or the LLM plugins:

| Plane | Tag | Publishes | Cost |
|---|---|---|---|
| shell | `vX.Y.Z` | `jafar-shell` (fat jar; the `jafar-shell` module builds it, the `jfr-shell` module publishes it), `jfr-shell-jdk`, `jfr-shell-jafar` | ~18 MiB |
| core | `core/vX.Y.Z` | `jafar-parser` (+parser-core/codegen), `jafar-tools`, `jafar-gradle-plugin`, `jafar-virel-writer`; tags `go-parser/vX.Y.Z` | ~1 MiB |
| mcp | `mcp/vX.Y.Z` | `jafar-mcp` (fat jar; the `jfr-mcp` module publishes it), and `jfr-mcp`, a POM that relocates the former coordinates to it | ~14 MiB |
| llm-anthropic | `llm-anthropic/vX.Y.Z` | `llm-anthropic` | ~29 MiB |
| llm-openai | `llm-openai/vX.Y.Z` | `llm-openai` | ~0.1 MiB |

Versions are **derived from tags** (`gradle/version-from-tag.gradle` — the single source of
truth for the root build, every subproject, and the included `jafar-gradle-plugin` build).
Exactly on a plane's tag → `X.Y.Z`; elsewhere → `X.(Y+1).0-SNAPSHOT`, the minor after the newest
tag of the plane's shape (Maven orders `X.Y.Z-SNAPSHOT` before `X.Y.Z`; RELEASING.md, "Why the next minor"); a
plane that has never been tagged rides the newest bare `vX.Y.Z` number until its first tag
lands. No version number is ever edited; a release is made by tagging.

## Releasing (agent procedure)

1. **Update CHANGELOG.md** — section header `## [<tag>]` (e.g. `## [core/v0.30.1]`) holding that
   release's notes; commit and push to `main`
2. **Before tagging**, check what users will be told to run (#353):
   - `./gradlew test shadowJar spotlessCheck` (the full gate) and `scripts/check-jbang-refs.sh`
     (every `<alias>@btraceio`, catalog file link and `-D` placement in the docs, installers and
     shell messages, against the live [btraceio/jbang-catalog](https://github.com/btraceio/jbang-catalog));
   - R1 on the jars just built, for the planes being released. The catalog aliases run these
     jars' entry points (`jafar-shell` runs the jar's `Main-Class`, `jfr-shell` runs
     `io.jafar.shell.Main`, `jafar-mcp` and `jfr-mcp` the mcp jar's `Main-Class`), so run them the same way.
     Before the tag exists the build's version is the minor after the newest tag, `-SNAPSHOT`
     (`gradle/version-from-tag.gradle`), so `--version` prints that, not the coming release;
     `build/libs` keeps jars of earlier versions, so take the newest:
     ```bash
     SHELL_JAR=$(ls -t jafar-shell/build/libs/jafar-shell-*-all.jar | head -1)
     java -jar "$SHELL_JAR" --version
     java -jar "$SHELL_JAR" show <recording.jfr> "events/jdk.ExecutionSample | count()"
     printf 'exit\n' | java -jar "$SHELL_JAR" -q <heap.hprof>        # opens at hdump>
     java -cp "$SHELL_JAR" io.jafar.shell.Main --version                  # the jfr-shell alias
     scripts/mcp-handshake.sh    # the newest jfr-mcp/build/libs/jafar-mcp-*-all.jar answers
                                 # `initialize` over stdio with serverInfo.name jafar-mcp
     ```
     and the README's quick-start examples for what the release changes. Fix what fails before
     the tag: once it is pushed, the release is out.
3. **Release**: `scripts/release.sh [--dry-run] [plane] <major|minor|patch>` — derives the
   version from the newest tag of the plane, tags, pushes. Dry-run first is the standing
   practice.

Do **not** hand-run `git tag` unless the script cannot run; then run exactly what its dry run
prints (RELEASING.md, "Tag the plane's release"). When several planes release on one commit and
one of them has never been tagged, run every dry run before the first tag and push core, shell,
then the rest (RELEASING.md, "Several planes on one commit"). The tag pushes trigger the release
workflow,
which:
- uploads **only that plane's artifacts** to the Central Portal (Sonatype). **A maintainer then
  clicks Publish on each deployment** at https://central.sonatype.com/publishing/deployments; until
  then the run is green and nothing is installable (RELEASING.md, "Publish the deployments by hand")
- moves **only that plane's entries** in `jfr-shell-plugins.json` (never a downgrade; through a
  pull request it opens, `release-catalog/<plane>-<version>`, because `main` takes changes only
  through the merge queue) and in [btraceio/jbang-catalog](https://github.com/btraceio/jbang-catalog) (its
  aliases exist for shell/mcp/core planes; the LLM plugins have no jbang aliases — they install
  from the shell's plugin catalog)
- on a core release, tags `go-parser/vX.Y.Z` (validated first: a Go module version is immutable
  once the proxy has served it)
- creates the GitHub Release with the changelog section **matched by the tag**; the notes fall
  back to the bare-version header, and to the tag text if no section exists

### The mcp plane publishes two artifacts

`io.btrace:jafar-mcp` (the fat jar) and `io.btrace:jfr-mcp`, the coordinates it had up to 0.30.0:
a POM with no jar whose `<distributionManagement><relocation>` sends Maven and Gradle to
`io.btrace:jafar-mcp` at the same version. Both are publications of `:jfr-mcp`
(`jfr-mcp/build.gradle`), so the one publish step ships both, and
`./gradlew :jfr-mcp:verifyRelocationPom` (part of `check`) fails the build when the POM stops saying
that. **Not covered by any test here (R8):** that Maven Central accepts the POM-only component, and
that a consumer is actually redirected. After the first mcp release that carries it, check both:

```bash
V=<released version>
curl -fsS https://repo1.maven.org/maven2/io/btrace/jfr-mcp/$V/jfr-mcp-$V.pom | grep -A4 '<relocation>'
mvn -q dependency:get -Dartifact=io.btrace:jfr-mcp:$V     # warns "relocated to io.btrace:jafar-mcp", fetches that jar
ls ~/.m2/repository/io/btrace/jafar-mcp/$V/jafar-mcp-$V.jar
```

When the day comes to stop publishing under the old coordinates, delete the `relocation`
publication and `verifyRelocationPom`; the relocation POMs already released stay where they are.

## Coupling rules an agent must respect

- **Self-contained planes release independently.** The shell and MCP fat jars embed everything;
  their manifests record exactly which io.btrace modules and versions went in
  (`Embedded-Modules:`, read with `unzip -p jar META-INF/MANIFEST.MF | grep Embedded-Modules`).
  When an agent updates an embedded dependency and releases the app, the release notes must say
  so — the app release is the only way that fix reaches the app's users.
- **Backend and LLM plugins resolve the shell's interfaces at run time** (classloader
  delegation), so a *non-breaking* shell-core change ships nothing outside the shell and mcp
  planes. An **API-breaking change** (flagged by the PR's japicmp gate — see [Gates.md](Gates.md) —
  and a major version bump per the plugin API policy) requires tagging every SPI-consuming plane
  — shell, mcp, llm-anthropic, llm-openai — the same day, each with its own number. The API
  baselines follow the newest plane tag (`scripts/api-baseline.sh`), never a hardcoded version.
  Never publish a breaking SPI change without those tags.
- **The Go module versions with the core plane** (parser parity — see AGENTS.md): a core release
  tags it; other planes must not.
- **jbang-catalog**: `jafar-shell` aliases = the shell plane, `jafar-mcp` and its former name
  `jfr-mcp` = the mcp plane,
  `jafar-tools` (latest-only) = the core plane. Update only what moved.
- **jfr-shell-plugins.json**: each plugin entry carries its own version; only the released
  plane's entries move (`jq` keyed per plugin, never `.plugins[]` mass-bump). Never a SNAPSHOT;
  never a downgrade of a plane's line.

## Post-release

main reports each plane's `<newest tag's next minor>-SNAPSHOT` automatically the moment the
tag exists, and the jbang-catalog commits are automatic. One step is left on a release that moves
plugin entries (shell, llm-anthropic, llm-openai): `update-plugin-catalog` opens the PR
`release-catalog/<plane>-<version>` with the `jfr-shell-plugins.json` change and dispatches
`pr-tests.yml` and `pr-e2e.yml` on it (a PR opened with `GITHUB_TOKEN` starts no `pull_request`
run). Add it to the merge queue once Maven Central serves the released plugins:
`PluginRegistry` reads the file from main at run time. Opening the PR needs the repository setting
"Allow GitHub Actions to create and approve pull requests"; without it the job fails and names the
branch to open the PR from. `release.yml`'s `update-jbang-catalog` waits about
10 minutes for Maven Central; when Central lags past that, the scheduled sync workflow
(`sync-jbang-catalog.yml`) retries each plane on its own: the shell's files by the newest
`vX.Y.Z` release, the mcp's by `mcp/vX.Y.Z`, core's `jafar-tools-latest` wrapper by
`core/vX.Y.Z`, with the edits of `scripts/jbang-catalog.sh` (the release job uses it too).
GitHub runs the schedule less often than its 30 minutes; Actions, Sync JBang Catalog, Run
workflow runs it at once.

## Verification an agent owes a release

The version gates are regression-tested: `scripts/tests/test_derive_version.sh` pins the
tag derivation (on-tag release, past-tag snapshot, plane isolation, the untagged-plane
fallback, newest-anywhere) and `scripts/tests/test_release_plan.sh` pins the release
preflight (dry-run derivation, the branch policy, and the refusal of a repository with
no release tags — the "untagged-*" incident class).

```bash
scripts/release.sh --dry-run [plane] <type>     # branch policy + tag/version derivation
./gradlew test shadowJar spotlessCheck          # the full gate before tagging
scripts/check-jbang-refs.sh                     # docs/installers vs the live JBang catalog
# after publish:
jbang --fresh jafar-shell@btraceio --version    # shell catalog, ~2h after publish (Maven sync)
# versioned-artifact availability (per plane):
#   https://central.sonatype.com/artifact/io.btrace/<artifact>/<version>
```

## Manual release (emergency only)

If the workflow fails, publish **the plane's artifacts only** — the same tasks the workflow's
plane-gated steps run, e.g. for the core plane:

```bash
SONATYPE_USERNAME=xxx SONATYPE_PASSWORD=xxx \
  ./gradlew :virel-writer-java:publishAllPublicationsToMavenCentralRepository \
            :parser:shadowJar :parser:publishAllPublicationsToMavenCentralRepository \
            :tools:shadowJar :tools:publishAllPublicationsToMavenCentralRepository
# gradle plugin (also core plane):
cd jafar-gradle-plugin && ./gradlew publishAllPublicationsToMavenCentralRepository
```

Then move the plane's catalog entries and jbang aliases by hand, following the same plane rules.
The workflow run for the same tag would have done exactly this list — do not invent steps.