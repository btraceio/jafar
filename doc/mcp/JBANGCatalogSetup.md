# The JBang Catalog (btraceio/jbang-catalog)

Jafar's JBang aliases (`jbang <alias>@btraceio`) live in the external
[btraceio/jbang-catalog](https://github.com/btraceio/jbang-catalog) repository. This page describes
what is there, which files jafar's release automation moves, and how to check an alias by hand. The
catalog's own [README](https://github.com/btraceio/jbang-catalog#readme) is the user-facing guide.

## Layout

`jbang-catalog.json` defines the aliases. An alias either names a Maven coordinate, which runs the
jar's own `Main-Class`, or a launcher script in the repository, whose `//MAIN` names the class
(BTrace's launchers have none):

| Alias | `script-ref` | Runs |
|---|---|---|
| `jafar-shell` | `io.btrace:jafar-shell:<version>` | the jar's `Main-Class`, `io.jafar.shell.unified.Main` (the unified shell) |
| `jafar-shell-latest` | `jafar-shell-latest.java` | `//DEPS io.btrace:jafar-shell:<next patch>-SNAPSHOT`, `//MAIN io.jafar.shell.unified.Main` |
| `jfr-shell` | `jafar-shell.java` | `//DEPS io.btrace:jafar-shell:<version>`, `//MAIN io.jafar.shell.Main` (jfr-shell, JFR only) |
| `jafar-mcp` | `io.btrace:jafar-mcp:<version>` | the jar's `Main-Class`, `io.jafar.mcp.Main` |
| `jafar-mcp-latest` | `jafar-mcp-latest.java` | `//DEPS io.btrace:jafar-mcp:<next patch>-SNAPSHOT`, `//MAIN io.jafar.mcp.JafarMcpServer` |
| `jfr-mcp`, `jfr-mcp-latest` | the same `script-ref` as `jafar-mcp`, `jafar-mcp-latest` | the server's former name, kept so that commands and client configurations written for it keep working |
| `jafar-tools-latest` | `jafar-tools-latest.java` | `//DEPS io.btrace:jafar-tools:<next patch>-SNAPSHOT`, `//MAIN io.jafar.tools.Main` |
| `btrace`, `btrace-latest` | `btrace.java`, `btrace-latest.java` | BTrace; not moved by jafar |

The `-latest` launchers resolve snapshots from
`https://central.sonatype.com/repository/maven-snapshots/` (their `//REPOS` line). Their
`<next patch>-SNAPSHOT` is the patch after the plane's newest release, the version main builds
(`gradle/version-from-tag.gradle`): `0.30.1-SNAPSHOT` once `0.30.0` is released. Up to `0.30.0`
main built `<version>-SNAPSHOT`, which Maven orders before the release; a wrapper still naming such
a snapshot reads as behind (`scripts/jbang-catalog.sh status`), and the scheduled sync moves it.

There is no `-dev` alias: the development snapshot's alias is `jafar-mcp-latest` (the catalog renamed
`jfr-mcp-dev` to `jfr-mcp-latest` long before the server itself was renamed). The installer
`jfr-mcp/install.sh` with `JAFAR_MCP_DEV=1` installs `jafar-mcp-latest@btraceio` as the `jafar-mcp-dev`
command (`jbang app install --name jafar-mcp-dev jafar-mcp-latest@btraceio`).

**The artifact was `io.btrace:jfr-mcp` up to 0.30.0.** Until the first `io.btrace:jafar-mcp` release
is on Maven Central, all four mcp aliases still resolve `io.btrace:jfr-mcp`: `jafar-mcp` and `jfr-mcp`
pin `io.btrace:jfr-mcp:0.30.0`, and `jafar-mcp-latest.java` names `io.btrace:jfr-mcp:0.30.0-SNAPSHOT`.
The mcp plane's first catalog update after that release rewrites the artifactId along with the
version (`scripts/jbang-catalog.sh`), under both alias names.

## Automated Updates

The jafar repository's GitHub Actions workflows update these files. Both make their edits with
`scripts/jbang-catalog.sh`, which changes only the `script-ref` version of an alias and the version
token of a `//DEPS io.btrace:...` line; it never touches `//MAIN`, `//REPOS` or descriptions.

### Release Workflow (release.yml)

When a plane is released (a `vX.Y.Z`, `mcp/vX.Y.Z` or `core/vX.Y.Z` tag), the
`update-jbang-catalog` job waits about 10 minutes for that plane's artifact on Maven Central,
then moves only that plane's files with `scripts/jbang-catalog.sh update` and pushes:

| Plane | Files |
|---|---|
| shell | the `jafar-shell` alias (`io.btrace:jafar-shell:<version>`), `jafar-shell.java` (`<version>`), `jafar-shell-latest.java` (`<next patch>-SNAPSHOT`) |
| mcp | the `jafar-mcp` alias and the `jfr-mcp` alias (both `io.btrace:jafar-mcp:<version>`), `jafar-mcp-latest.java` (`io.btrace:jafar-mcp:<next patch>-SNAPSHOT`) |
| core | `jafar-tools-latest.java` (`<next patch>-SNAPSHOT`) |

No entry moves down: a release older than what the catalog has (an older line's patch) leaves it
as it is. When Central lags past the wait, the sync workflow below retries.

### Sync Workflow (sync-jbang-catalog.yml)

Runs every 30 minutes (GitHub may run it less often; it can also be run by hand), one job per
plane, shell, mcp and core, one after another. Each job:

1. Takes the plane's newest release (`vX.Y.Z`, `mcp/vX.Y.Z` or `core/vX.Y.Z`) and asks
   `scripts/jbang-catalog.sh status` whether the plane's catalog entries are already at it
2. If not, checks the plane's artifact on Maven Central (`jafar-shell`, `jafar-mcp` or
   `jafar-tools`)
3. If it is there, moves only that plane's files (`scripts/jbang-catalog.sh update`) and pushes;
   if it is still missing 24 hours after the release was published, opens a "Maven Central sync
   failed" issue for that release, unless one (open or closed) already exists. A catalog already
   past the plane's newest release is left as it is

Anything else in the catalog (a new alias, a description, a `//MAIN` line) is changed by a pull
request to btraceio/jbang-catalog.

## Checking an Alias

```bash
# Released versions
jbang jafar-mcp@btraceio --stdio
jbang jafar-shell@btraceio --version

# Development snapshots
jbang jafar-mcp-latest@btraceio --stdio
jbang jafar-shell-latest@btraceio --version

# What JBang resolves for an alias
jbang info tools jafar-mcp@btraceio
```

## Troubleshooting

### An alias still runs the previous release

1. Check that Maven Central serves the release, e.g. for jafar-mcp `<version>`:
   ```bash
   curl -I https://repo1.maven.org/maven2/io/btrace/jafar-mcp/<version>/jafar-mcp-<version>.pom
   ```
   (`io/btrace/jfr-mcp/0.30.0/jfr-mcp-0.30.0.pom` for 0.30.0 and earlier, which were published as
   `io.btrace:jfr-mcp`.)
   The catalog moves once it does (release workflow, or the next sync run).
2. Make JBang re-read the catalog and dependencies:
   ```bash
   jbang --fresh jafar-mcp@btraceio --stdio
   ```

### A `-latest` alias cannot find its snapshot

Check that the snapshot is published, e.g.:

```bash
curl -I https://central.sonatype.com/repository/maven-snapshots/io/btrace/jafar-mcp/<version>-SNAPSHOT/maven-metadata.xml
```

The artifactId and the version in that path are the ones the launcher's `//DEPS` line names.

### `<alias>@btraceio` does not resolve

```bash
jbang catalog add --name btraceio https://raw.githubusercontent.com/btraceio/jbang-catalog/main/jbang-catalog.json
jbang catalog list
jbang alias list btraceio
```
