# AGENTS.md

## Language

Everything in this repository is done in **English**:

- code, comments, and doc comments — English;
- commit messages — English;
- documentation (`README.md`, `LUAUNIT.md`, and any new docs) — English;
- pull request titles and descriptions — English.

## Project notes

- This is a fork of [EmmyLua/IntelliJ-EmmyLua](https://github.com/EmmyLua/IntelliJ-EmmyLua);
  upstream is merged in periodically, local commits sit on top.
- **A file that came from upstream keeps its path and its name.** This fork
  never renames or moves such a file, so its history stays comparable with
  upstream. Its *contents* may be edited (imports, hook points): the LuaUnit
  code is referenced from `LuaRunConfigurationProducer`, `LuaMobDebugProcess`,
  `LuaQualifiedNameProvider` and `editor/structure/*`, so moving a LuaUnit
  class means updating those references and `META-INF/emmylua-core.xml`.
  Files this fork added itself are free to move.
- The LuaUnit integration (JUnit-style test runner) is documented in
  [LUAUNIT.md](LUAUNIT.md); its sources live under
  `src/main/java/com/tang/intellij/lua/debugger/luaunit/` and
  `src/main/resources/luaunit/`. The Kotlin sources are split by feature:
  `discovery/` (the Lua text and the manifest, no IDE UI), `protocol/` (the
  runner wire: events, JSON, traces, the bundled Lua script), `run/` (the
  configuration and the processes), `console/` (the test tree and the console),
  `snapshot/` (the state at a failure and the restored tab),
  `editor/{inlay,marker,fixture,intent}`, `nav/` (symbols and the structure
  view) and `util/`. Keep the dependency direction: `discovery`, `protocol` and
  `util` do not depend on the other subpackages and use as little of
  `com.intellij.*` as they can (they are the part testable without the IDE);
  `run` may use them; `console`, `snapshot` and `editor` may use everything.
- Building the plugin (both targets):
  `./gradlew buildPlugin -DIDEA_VER=2025.3 -x bunch -x buildSearchableOptions --offline`
  and the same with `-DIDEA_VER=2026.2`. Do **not** pass `-PlocalIde` for the
  2026.2 build: the SDK comes from the Gradle cache (`IU-262.8665.258`) together
  with its dependencies; a locally installed IDE has a different build and its
  artifacts are usually not cached. `-x bunch` is mandatory — `bunch` resets the
  working tree.
- **While working on a change, build only the 2025.3 target** — it is what the
  sandbox runs. The 2026.2 target is built only before a release (the `release`
  skill), not on every iteration.
- When both targets are built (a release), build **2026.2 first and 2025.3
  last**: the build outputs (classes, jars, patched `plugin.xml`) are shared
  between the versions, and the last build decides what `runIde` /
  `build/runit` sees as up to date. Ending on 2025.3 keeps the sandbox start
  from recompiling; the reverse order makes `build/runit` rebuild before every
  start.
- Releasing (version bump, both artifacts, tag, GitHub release, and the
  per-release GitHub milestone that is closed by it) is described in the
  `release` skill. Every release has a milestone named after its tag, every
  shipped issue sits in it, and new issues are filed into the open milestone of
  the next release.

## GitHub issues and Jira

- Every GitHub issue of this repository is duplicated as a **subtask of
  [HERMES-9010](https://btask.beeline.ru/browse/HERMES-9010)** ("Lua: Тестовая
  инфраструктура"): issue type "Подзадача", parent `HERMES-9010`, the summary
  is the issue title translated into Russian (no `#N` prefix) — everything in
  Jira is written in Russian — the description carries the commits and
  the version the change ships in. The GitHub issue is linked into the
  subtask's **links** (a web link, `POST /rest/api/2/issue/<KEY>/remotelink`)
  and **never repeated in its text** — neither the URL nor `#N`. The `issues`
  skill does it as the first step of the issue cycle.
- **A `beeline.ru` link never appears in GitHub** — not in an issue, a comment,
  a PR, the release notes or a commit. The Jira subtask is named in the GitHub
  issue by its key as plain text (`HERMES-1234`), never as a URL or a markdown
  link: the tracker is internal, GitHub is not.
- Other GitHub links (another issue, a commit, a release) are written as full
  URLs (`https://github.com/neopaf/IntelliJ-EmmyLua/issues/12`); a bare `#99`
  is dead text in Jira and in the docs.
- Every release writes a comment into
  [HERMES-9010](https://btask.beeline.ru/browse/HERMES-9010) listing the
  subtasks of the release as links, and the GitHub release notes carry the same
  list, so both sides say what went into the version (the `release` skill).
- The release ends with a push to the corporate mirror:
  `git push vimpelcom master` and `git push vimpelcom v<ver>`
  (`https://git.vimpelcom.ru/products/hermes/tools/intellij-emmylua.git`).
- **Every GitHub push is mirrored to `vimpelcom`**: after `git push origin
  <ref>` push the same ref — `git push vimpelcom <ref>` — so the corporate
  mirror never falls behind.
- «Хорошо» (the approval of finished work) is the whole cycle at once: the
  GitHub issue **and its subtask of `HERMES-9010`**, a branch named after the
  issue, commit, push (to both remotes), merge into `master`, then the issue is
  written off and closed — without asking "commit or push?".
- After building the plugin for a piece of work, **launch the sandbox** so the
  change can be tried by hand: `./gradlew runIde -DIDEA_VER=2025.3 --offline`
  (a long-running GUI, start it in the background and leave it running).
  **Start it automatically after every build, without asking** — a build that
  leaves the sandbox closed is not finished. The user may close the sandbox
  when they are done testing; the next build starts it again, and a closed
  sandbox is never a failure. The sandbox IDE log is under
  `build/2025.3/idea-sandbox/IU-2025.3/log/idea.log`.
- **After a release, do not launch the sandbox at all** — the release is the
  end of the work, the user starts the IDE when they want to check it.

## Sandbox

- Do **not** check the built plugin archive with `unzip -t` (or any other zip
  validation) before launching the sandbox. A `ZipException` / `invalid stored
  block lengths` in the sandbox log is not a corrupted jar: it means the plugin
  was rebuilt while the sandbox was running and the running JVM read the jar
  mid-write. The fix is a restart, not an archive check.
- The order is: stop the running sandbox, build
  (`./gradlew buildPlugin -DIDEA_VER=2025.3 -x bunch -x buildSearchableOptions
  --offline`), then start it (`./gradlew runIde ...`). Never rebuild into the
  sandbox while the IDE is up.
- **Before starting the sandbox, check whether any other IDEA is already
  running** (a regular installed IntelliJ IDEA, or a leftover sandbox JVM) with
  `pgrep -fl 'idea|idea-sandbox'` or `ps aux | grep -i idea`. There is not
  enough memory on this machine for two IDEs at once. If another IDEA is up, do
  **not** start the sandbox: ask the user whether it may be killed, and only
  proceed (kill it, then start the sandbox) after an explicit yes.
- After every sandbox start (a rebuild followed by `runIde`), publish a
  numbered table of the user's standing requests with their status: done and
  waiting for a check, in progress, not done. Drop a row once the user confirms
  it with "OK".

## Diff viewers

- In every diff viewer the plugin opens, **expected is always on the left and
  actual on the right**: `SimpleDiffRequest(title, expected, actual, "Expected",
  "Actual")`. This applies to the LuaUnit failure inlay, the console, and any
  new comparison UI.
