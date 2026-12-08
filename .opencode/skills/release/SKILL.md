---
name: release
description: Use when the user says «релиз», «выпусти», «release», or asks to tag/publish a version of the IntelliJ-EmmyLua plugin — building both artifacts (IDEA2025.3 and IDEA2026.2), bumping gradle.properties, creating the annotated tag and the GitHub release with the two zip files, and keeping the per-release GitHub milestones in order.
---

# Releasing the IntelliJ-EmmyLua plugin (`/Users/paf/Documents/IntelliJ-EmmyLua`)

A release = bump the version → build **both** artifacts → tag → GitHub release with
two zips → close the release's milestone and open the next one.

## 0. Before building

- The working tree is `master`, clean, `origin/master` pulled.
- Ask for the version when it is not named. The scheme is `1.4.26-pafN` in
  `gradle.properties`; the next one is the next `pafN`. If the file already has
  a bumped but unreleased version (no tag/release), offer to release that one
  instead of bumping again.
- Bump: `sed -i '' 's/^version = .*/version = <ver>/' gradle.properties` and
  commit `chore: bump version to <ver>` (English, like the whole repository).
- **Stop the sandbox before building**: `pkill -f "com.intellij.idea.Main"`,
  otherwise `runIde` holds `build/` and the build fights it. Do **not** start
  it again after the release: after a release the sandbox is not launched at
  all (the user starts the IDE themselves when they want to check it).

## 0.1 Milestones: one per release

Every GitHub release has a milestone named exactly after its tag (`v<ver>`), and
every issue that shipped in that release is attached to it. This is how the
history reads "what went into which version" — keep it that way, it is not
optional. The whole history is already backfilled (`v1.4.26-paf1` …
`v1.4.26-paf26`, all closed with their issues; only the pre-fork 2022 issues
have no milestone).

- The **open** milestone is always the next release (`v<next>`); it was created
  at the end of the previous release (see §4).
- New issues are filed **into the open milestone** unless the user says
  otherwise: `gh issue create --repo neopaf/IntelliJ-EmmyLua --milestone v<next> …`.
- Before tagging, check that the milestone for this version exists and that
  every issue of the release sits in it:

```bash
gh api "repos/neopaf/IntelliJ-EmmyLua/milestones?state=open&per_page=100" --paginate \
  -q '.[] | "\(.number)\t\(.title)\t\(.open_issues)/\(.closed_issues)"'
gh issue list --repo neopaf/IntelliJ-EmmyLua --state all --search 'no:milestone'
```

- If the release version differs from the open milestone's title (a version was
  skipped), rename the open one instead of creating a second open milestone:
  `gh api -X PATCH repos/neopaf/IntelliJ-EmmyLua/milestones/<n> -f title=v<ver>`.


## 1. Build both artifacts

```bash
cd /Users/paf/Documents/IntelliJ-EmmyLua
./gradlew buildPlugin -DIDEA_VER=2025.3 -x bunch -x buildSearchableOptions --offline
./gradlew buildPlugin -DIDEA_VER=2026.2 -x bunch -x buildSearchableOptions --offline
```

Result: `build/distributions/IntelliJ-EmmyLua-<ver>-IDEA2025.3.zip` and
`...-IDEA2026.2.zip`.

Key details:

- **`-x bunch` is mandatory**: `bunch` runs `git reset --hard` and
  `git clean -d -f` — it would wipe uncommitted work.
- **Build 2026.2 WITHOUT `-PlocalIde`**. Gradle takes the SDK from its own cache
  (`~/.gradle/caches/8.14/transforms/*/transformed/ideaIU-2026.2-aarch64`,
  build `IU-262.8665.258`), and every dependency (`java-compiler-ant-tasks`,
  `java-gui-forms-*`, `util-jdom`) for that build is cached in
  `~/.gradle/caches/modules-2`. `-PlocalIde="/Applications/IntelliJ IDEA.app"`
  points at the locally installed IDE (for example `262.10968.63`), whose
  artifacts are usually not cached → an offline build fails.
- `--offline` is the norm: `download.jetbrains.com` answers 451 (VPN needed).
- `instrumentCode: New files were found` / `Failed to delete` — that is
  `.DS_Store` inside `build/instrumented`: `rm -rf build/instrumented` and retry.
- If the needed SDK build/dependencies are still missing and there is no
  network: create a local file Maven repository out of the cached `262.8665.258`
  artifacts renamed to the required version (plus `maven-metadata.xml`) and pass
  `-I init.gradle` with
  `allprojects { repositories { maven { url = uri("<dir>") } } }`. This is a
  local-machine workaround; never commit it.

Check the artifacts:

```bash
ls -la build/distributions/*<ver>*.zip
unzip -l build/distributions/IntelliJ-EmmyLua-<ver>-IDEA2025.3.zip | head
```

It is worth confirming the fresh classes/scripts are inside (`unzip -l` on the
jar under `EmmyLua/lib/`).

## 2. Tag

```bash
git tag -a v<ver> -m "<KEY> <summary>"
git push origin v<ver>
```

The tag message follows the repository style: `LUAUNIT #NN <short summary>`
(see `git for-each-ref --format='%(contents:subject)' refs/tags | tail`).

## 3. GitHub release

The repository is `neopaf/IntelliJ-EmmyLua` (pass `--repo` explicitly: `gh`
defaults to the `upstream` fork `EmmyLua/IntelliJ-EmmyLua`, where we only have
read access).

```bash
gh release create v<ver> --repo neopaf/IntelliJ-EmmyLua \
  --title "v<ver> — <summary>" \
  --notes "<paragraph: what changed>

Issues in this release:
- https://github.com/neopaf/IntelliJ-EmmyLua/issues/<n> — <title>
- https://github.com/neopaf/IntelliJ-EmmyLua/issues/<n> — <title>

Artifacts (the same source, two platform targets):
- IntelliJ-EmmyLua-<ver>-IDEA2025.3.zip — IntelliJ IDEA 2025.3 (build 253.*)
- IntelliJ-EmmyLua-<ver>-IDEA2026.2.zip — IntelliJ IDEA 2026.2 (build 262.*, depends on the bundled intellij.testRunner.plugin)" \
  build/distributions/IntelliJ-EmmyLua-<ver>-IDEA2025.3.zip \
  build/distributions/IntelliJ-EmmyLua-<ver>-IDEA2026.2.zip
```

The "Issues in this release" list is the milestone's issues as **full links**
(`https://github.com/neopaf/IntelliJ-EmmyLua/issues/<n>`, never `#<n>`) — the
same list the Jira comment of §3.2 carries, so GitHub and Jira say the same
thing about the version. No `beeline.ru` link ever appears in the release notes
or in any other GitHub text: the Jira subtasks are listed there by their keys,
as plain text.

Verify: `gh release view v<ver> --repo neopaf/IntelliJ-EmmyLua --json
tagName,assets` — both zips present, the release is Latest.

### 3.1 Close the release milestone

Right after the release exists, close its milestone and put the release link in
it, so the milestone page and the release point at each other:

```bash
MS=$(gh api "repos/neopaf/IntelliJ-EmmyLua/milestones?state=open&per_page=100" --paginate \
  -q '.[] | select(.title=="v<ver>") | .number')
gh api -X PATCH repos/neopaf/IntelliJ-EmmyLua/milestones/$MS --input - <<EOF
{"state":"closed","due_on":"$(date -u +%Y-%m-%dT12:00:00Z)","description":"Released as [v<ver>](https://github.com/neopaf/IntelliJ-EmmyLua/releases/tag/v<ver>)."}
EOF
```

Use `12:00:00Z` for `due_on`: GitHub stores the due date in US/Pacific, so a
morning-UTC release otherwise lands on the previous calendar day.

Any issue that is still open in the milestone is moved to the next milestone
(it did not ship), never left in a closed milestone.

### 3.2 Comment the release into HERMES-9010

The Jira side of the version: a comment in
[HERMES-9010](https://btask.beeline.ru/browse/HERMES-9010) ("Lua: Тестовая
инфраструктура") that lists the subtasks the release shipped, as links, plus
the release link. Each subtask carries the `[#N]` of its GitHub issue, so the
comment is the same list as the release notes of §3. Write it through
`~/bin/jira` (wiki markup; no paired `*` and no backticks):

```bash
~/bin/jira api POST /rest/api/2/issue/HERMES-9010/comment "$(python3 - <<'EOF'
import json
body = """Релиз [v<ver>|https://github.com/neopaf/IntelliJ-EmmyLua/releases/tag/v<ver>] (IntelliJ-EmmyLua).
Что вошло:
* <what shipped> — подзадача [HERMES-<sub>|https://btask.beeline.ru/browse/HERMES-<sub>]
GitHub: https://github.com/neopaf/IntelliJ-EmmyLua/milestone/<ms>"""
print(json.dumps({"body": body}))
EOF
)"
```

Close every subtask of the release (`Done`) that is not closed yet: the
version shipped them. Check with
`~/bin/jira api GET "/rest/api/2/issue/HERMES-9010?fields=subtasks"`.

## 4. After the release

- **Open the milestone of the next release**, so newly filed issues have a
  home (`v<next>` = the next `pafN`):

```bash
gh api -X POST repos/neopaf/IntelliJ-EmmyLua/milestones --input - <<EOF
{"title":"v<next>","state":"open","description":"Next release. Issues are assigned here as they are filed; closed by the release skill."}
EOF
```

- Do **not** launch the sandbox: the release ends the work.
- Push the release to the corporate mirror, last of all:

```bash
git push vimpelcom master
git push vimpelcom v<ver>
```

  (`vimpelcom` = `https://git.vimpelcom.ru/products/hermes/tools/intellij-emmylua.git`;
  the mirror may be behind — an `origin`-first push is what makes it a
  fast-forward.)
- Push nothing else "while at it"; Jira versions and similar only when asked.
- A short report: version, release link, asset list, commits, and the milestone
  link with the number of issues it closed.
