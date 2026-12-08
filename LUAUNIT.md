# LuaUnit Integration

EmmyLua ships a JUnit-style test runner for [LuaUnit]-driven test suites.
A run configuration discovers the cases, runs them with your Lua interpreter,
and shows the results in the standard IntelliJ test tree: green/red nodes,
per-case output, failure diffs, ignored cases, rerun-failed, and debugging.

## The layout it expects

```
<project root>/
├── run_tests.lua           # or tests/run_tests.lua — the manifest
├── tests/
│   ├── run_tests.lua       # the manifest (either place works)
│   ├── ss7/
│   │   ├── test_decode_ss7.lua   # a suite file (listed in the manifest)
│   │   ├── test_ss7_data.lua     # a data module the suites generate cases from
│   │   └── ...
│   └── ...
└── src/                    # the code under test (require()'d by the tests)
```

- The **manifest** (`run_tests.lua`) is a Lua array of file paths, relative to
  the project root. A whole-line `--` comment above a run of entries is a
  **section title** and becomes a group node in the test tree. A commented-out
  entry is hidden from the run.
- The **project root** is where `require('tests/...')` and the manifest paths
  resolve from — normally the directory opened in the IDE. It is also the
  default working directory of every run configuration.

## Declared cases

A case is either a plain function or a table method, both recognized:

```lua
function test_checksum() ... end          -- TestSuite.test_checksum
function TestSuite:test_marker() ... end  -- TestSuite.test_marker
```

## Generated cases (data-driven)

The common shape of this project: a data table of rows, and a loop that builds
one case per row. Both a separate data module and a local table work:

```lua
-- data in another file (tests/ss7/test_ss7_data.lua)
local tests = require('tests/ss7/test_ss7_data')

-- data in the same file
local testData = {
    { id = 'CCR_5G', hexData = '0100...' },
    { id = 'SY_STR', desc = 'session termination' },
}

for _, v in pairs(testData) do
    TestSuite['test_' .. v.id] = function() ... end
end
```

Rules the discovery follows:

- the case name is `<table>.<prefix><row name>`, where the row name is the
  row's `desc` when it has one, otherwise its `id`;
- each row of the table is one case, sorted by the row's line in the file;
- a commented-out row (`-- id = 'x'`) is still discovered, but shown as
  **ignored** in the tree (it never runs);
- the tree node of a generated case points at the row's `id = "..."` line, so
  a double-click opens the data, not the loop.

## Files without cases

A file listed in the manifest may declare no test function at all: it is a
plain script, and loading it *is* the run. Such a file keeps its node in the
tree — the same file node a suite gets:

- a double-click on the node opens the file at its **first line** (a node
  whose file has cases toggles instead, as before);
- the node's context menu runs the file — `Run 'file.lua'`, `Debug 'file.lua'`
  and `Modify Run Configuration...` come from the node's location URL and
  start the whole script as one process (the FILE scope of the manifest's
  entry line);
- a failure of the load (a missing module, a syntax error, an assertion in
  the script) is shown on the file's node and as a failure inlay on the right
  of the first line — the same `-- ❌ ...` hint a case gets, with the diff when
  the failure carried expected/actual values;
- the files the script opened while loading are its fixtures: they are shown
  in a block above the first line of the file;
- the file is tinted in the project view by the result of its load — green
  when the script finished, red when it failed.

## Ignoring a case

Comment the case out — it stays in the tree as **ignored** and never runs.
A data row can be commented line by line:

```lua
--{
-- id = 'CCR_HDAS-52', hexData = '0100...',
--}
```

A function inside a block comment is ignored the same way:

```lua
--[[ function TestSuite:test_slow() ... end ]]
```

A commented-out field inside a live row (`-- desc = '...'`) only disables
that field: the generator still reads the row.

A case can also opt out at run time:

```lua
function TestSuite:test_shard()
    luaunit.skip("Feature not implemented yet")
    ...
end
```

The case is reported as ignored with the given reason; the reason is also
shown next to the node in the tree.

## Case descriptions

The description of a case — active or ignored alike — is the free `-- ...`
line above its declaration, above the `{` of its data row, or above the `--[[`
opener of a block (shared by every case the block hides). A row's trailing
comment wins over the lines above it:

```lua
-- HDAS-93: disabled
{ id = 'CCR_HDAS-52', hexData = '0100...' },     -- from the lines above

{ id = 'SY_STR', desc = 'session termination' }, -- the trailing comment wins
```

The tree shows the description in parentheses next to the case name. The
structural lines of a commented-out table (`--{`, `--}`, `--[[`) are code,
not prose — they never become part of a description. A parenthesis never marks
code: the comment above a case uses it for a tail of the sentence
(`-- (MNRFSO, osa_subtype=MN_INTERNET).`) and for the parameters the case was
recorded with (`-- (uli_3, is_roaming_3, zone_3, "R"),`). Only a line of
punctuation, a table or key opener and a leading comma count as code. One blank
line between the comment and the declaration does not detach it: the comment
still describes the case below it.

## Running

- **Gutter icons** — in `run_tests.lua` the first line runs the whole suite,
  a section title line (`--SS7`) runs that group, and an entry line runs that
  single test file. In a suite file the **first line runs the whole file** —
  the same FILE scope the manifest's entry line starts — and in a plain data
  module the first line runs every suite file that builds cases from the
  module, all of them in one tab (one process per file). Below the first
  line, every case declaration (`function TestSuite:test_x()`) and every data
  row (`id = "..."`, in both suite files and data modules) gets the same
  marker with **Run** and **Debug** actions. A plain click on a marker that names one test runs it at once; the
  Run/Debug question is asked by a right click, which always opens the menu.
  A data row several suites build their cases from declares one case per
  generator. Its marker runs all of them in one tab on a plain click; the
  right-click menu lists **Run all N cases** and **Debug all N cases** first,
  then a labelled Run/Debug pair (plus Modify Run Configuration) per generator
  file.
- **A file node with cases in the tests tree** — its context menu carries Run,
  Debug and Modify Run Configuration for the whole file: the node itself has no
  location URL (a double-click toggles it), so the platform builds no entries
  there and the plugin supplies them. A file node without cases keeps its URL
  and the platform's own entries (see *Files without cases*).
- **A run configuration** — type *LuaUnit*. Its settings are the interpreter,
  the working directory (the project root by default), read-only test manifest,
  interpreter arguments and environment variables. Create it from the gutter,
  from the editor context menu, or manually.
- The scope of a run is one case, one file, one manifest section, or the whole
  manifest; the tree of a one-case run shows that single case.
- **Rerun failed tests** works, as well as the usual debug: breakpoints are set
  by absolute paths, the debugger connects through the bundled mobdebug and
  runs the suite processes one by one.

## The console

- The tree groups are the manifest sections; the root shows the totals
  (`Lua tests — N passed, M failed, K ignored`, each block only when present).
- A passed case prints a green `PASSED` line.
- A failed case shows the assertion message and, for `assertEquals`-style
  failures, an **expected/actual diff** viewer. When the expected value came
  from one of the case's own fixtures, the viewer opens that file as the
  Expected side (also from the tree and the console's comparison panel, not
  only from the editor hint), and the Actual side is written in the file's
  order and shapes.
- The files a case opened during its run (fixtures, `.json` resources) are
  recorded by the run and shown by the editor — above the case and in the
  fixture's own panel. The console output no longer prints them as
  `at fixture(path:line)` frames (the block is commented out in
  `LuaUnitTestConsole.applyCaseFinished` and can be restored).
- Framework frames (`luaunit.lua`, the runner itself, `[C]`) are stripped from
  failure traces; the remaining `file.lua:line` references are clickable.
- Plain test output (`print`, `dbg`) goes to the case node it belongs to.
- A failure caught and re-raised (`error(e)` after `pcall`) reports its **root
  cause**: the reason the console saw is shown instead of the wrapper's own
  message, and the call stack of the case is kept for its trace.
- **Double-click on a failed case** opens its source *and* the state the case
  had at the moment of the failure, in the Debug tool window: the frames of the
  failing call with their locals and upvalues, and the bottom frame
  **Test Globals** — the case's declaration as its position (a click opens it)
  and the globals of the run as its variables. `_G` is skipped: it only repeats
  every other global. A table is expanded level by level (up to the snapshot's
  depth); a table already written is referenced, and the reference still
  expands to that table's entries, so a shared table — or a cycle — is never a
  dead end. Every value the limits cut is marked as truncated. The limits are
  the depth (32), the number of entries of one table (1000), the length of one
  string (4096), the number of nodes (100 000) and the size of one snapshot
  (8 MB); the project store keeps 32 MB of states. The limits were measured on
  failing cases of a real project (7–8 thousand nodes, tables of up to 338
  entries and 27 levels deep, and a run of three cases that took 50 000 nodes
  with 2.7 MB): those snapshots carry no truncated value. A key of a table
  that is not a string or a number is shown by its own text — a function by
  its `file.lua:line` (`native` for a C function), a table by its size — not
  as a generic `<key>`. The
  window is a snapshot, not a live session: nothing can be stepped or
  evaluated, and the same window is reused for the next failed case. A value
  that names a place in the sources — a function's `file.lua:line` — is a
  link in its own row: a plain click on it opens the place, so the context
  menu's *Jump to Source* and its `F4` are not needed (both keep working). The
  place gets no "values inline" hint in the editor: the platform's hint only
  repeats the type of such a value. A case whose failure was not caught by
  the runner's own body handler (a
  `setUp`/`tearDown` failure, a file that did not load) has no snapshot — the
  double-click then only opens the source.
- The state window keeps the platform's **Console** tab, and the tab shows the
  output of the case the window belongs to: the raw output the run printed
  (with its `file:line` links), then the failure — in the very text the run's
  console shows, because the window prints it through the platform's own
  failure states (`TestFailedState`, `TestComparisonFailedState`) over its
  own small `Printer`. A comparison's `<Click to see difference>` link is the
  platform's, and opens the diff with the fixture's file as the Expected side.
  The output and the failure are stored with the case's snapshot, so the
  restored tab of a reopened project replays both into its own tree as well.
- **Copy Test Name** in the tree's context menu (`Command/Ctrl+C` while the
  tree has the focus) copies the name LuaUnit itself accepts: `test_ccri_cps_fail`
  for a declared function, the row's own `ccri_int` for a generated case. A
  group copies its shown name without the live `(N passed, ...)` counter, the
  root its short result line. The description the tree shows in parentheses is
  never copied. The key is the active keymap's `$Copy`: the console binds it
  to the tree, so `Command/Ctrl+C` copies this text rather than the platform's
  location URL, and a remapping of Copy in *Settings | Keymap* is honoured.
- The last run's tab is rebuilt after an IDE restart, once the Run (or Debug)
  tool window is opened: the tree, the totals, the per-case output and the
  comparison panel come back the way the workspace file kept them — and the
  editor marks and fixtures with them. So do the failure hints: the diff and
  the call stack of a case open as they did before the restart (the failure
  texts are kept for that).

## In the editor

- The fixtures of a case are shown in a block above its declaration
  (`function TestSuite:test_x()`) by file name; every file is a link of its own
  (the directory is kept for colliding base names), and a folder whose files
  are all among the fixtures is one link (`cca/*`) that opens a popup with its
  files. The entries come from the last run — a case that has never run shows
  none. The block is an editor inlay, not code vision.
- A data file a run saw a case open gets a notification panel: the links
  `✔ TestSuite.test_a, ✖ TestSuite.test_b`, the result being the colour of the
  link (green or red), and `N more` when the list is long. A click on a name
  goes to the declaration of that case; `N more` opens the rest as a popup.
  A name every entry shares (`setUp`) is left out — the file alone tells the
  entries apart — while the Related Symbol list keeps it.
- The gutter shows the result of the last run next to the declaration of a
  case — the `function TestSuite:test_x()` line, or the `id = "..."` row of a
  generated case. The icons are the ones of the test tree: a green tick for a
  pass, a crossed circle for a failed assertion (an expected/actual pair), a
  red error circle for anything else. The marker sits on the first non-blank
  character of the line. A commented-out case (a `--[[ ... ]]` block or a
  `-- id = "..."` row) keeps its case in the tree but never runs, so from the
  start it carries the crossed circle — before any run, and inside a block the
  mark sits on the declaration line itself, not on the `--[[` opener.
- A line whose data row feeds several generators may be covered by only some
  of its cases: a run of one generator updates that case and leaves the others
  as an older run left them. The status icon then keeps its colour — the
  result of the cases the newest run of the line really executed — and gets a
  small white dot in its top-right corner. The dot disappears only when one
  run executed every case of the line; a line no run has touched keeps the
  bare run arrow, without the dot.
- A failed assertion is marked at the line it broke on — the same line a
  double-click on the case opens, even in a helper of the suite
  (`ss7/M3UA.lua:887`). A generated case whose assertion named the field it
  compared (`Test failed: NAME: field`) is the exception: the mark sits on that
  field of the row. The case's own header is no fallback — the hint's suffix
  leads there, where the fixtures are.
- The hint reads `-- 200 ❌ 403`: the icon is the separator, the expected value
  is plain, the actual one is bold in the palette's error colour. The values are
  shown whole — a long one is not cut with an ellipsis — and what both of them
  share (`a.b.c = ` in a table comparison) is dimmed once, in front. A
  comparison's text is a link (hyperlink colour,
  underlined): a click opens the diff, or — on a line with several different
  comparisons — the list of them (`Select test to show diff (N)`). An
  `error()` has no diff: its text is red and underlined, and leads to the tests.
- A line with several failures ends with ` (N tests)`: on an assertion line the
  suffix opens the list of tests (`Select test to go to (N)`), whose entry goes
  to the declaration the tree's double-click goes to; on a row's header it is
  drawn the same way but leads nowhere. A line whose only failure is one
  test ends with that test's short name (`(test_x)`): the reader sees at once
  which case broke.
- The case the editor works on is the one the caret stands on: putting the
  caret on a line where **one** test failed selects that test, and the tests
  tree shows its node selected, exactly as after a click on it. The hint then
  shows that case's text and name, and `Related Symbol` goes to it at once.
  A line where several tests failed gives no choice — the run does not say
  which of them the reader means.
- When several tests failed on the same line with **different** texts, the hint
  hides the texts and reads `Click here/tree to select test (N)` in the link
  colour; a click opens the list of tests. A case opened from the run/debug
  tree is the reader's own choice: the hint then always shows that case's text,
  with its short name in the suffix (`(test_x)` instead of `(N tests)`),
  however many other failures the line carries.
- The tests and the fixtures are the platform's **Related Symbol** — the
  editor's *Go To | Related Symbol...*, with the platform's own key and no
  intention of the plugin in `Alt+Enter` (the plugin registers no shortcut of
  its own). A failure line lists the
  tests behind the hint, a declaration line the fixtures of the case (in
  alphabetical order), a fixture or a foreign test file the cases that used it.
  When a case was opened from the run/debug tree, its entry is the only one and
  the platform goes there at once, without a popup. The declaration of a
  generated case opens on its `id =` / `desc =` field, never on the opening `{`
  of the data table.
- *Go To | Symbol* (`Cmd/Ctrl+Alt+Shift+N`) lists the cases generated from data
  rows as `Suite:test_x`, next to the declared functions; the entry opens the
  row itself (its `id`/`desc`). A declared case is a symbol of its own already
  and is not repeated there.
- **Show Diff** stands in the root of the editor context menu, before the
  platform's *Compare with Clipboard*: it opens the failure's diff, or — with
  several different comparisons on the line and no case chosen in the tree —
  the list of them (`Select test to show diff (N)`). Its key is inherited from
  the IDE's own *Show Diff* (`use-shortcut-of`, the way the platform's own
  *View assertEquals Difference* borrows that key): *Settings | Keymap* says
  "inherited from Show Diff", and remapping *Show Diff* moves this item with
  it. The plugin wraps no platform action: away from a marked line
  *Go to Declaration*, *Duplicate Line* and *Show Diff* keep their own job
  untouched.
- A click on the hint opens its list at the mouse pointer: the suffix is the
  list of tests, the text of a comparison its diff. On an `error()` the text is
  red and underlined and leads to the test; a case known from the tree is never
  asked about — the click goes straight to it.
- The results of a run are published while it still goes, at most once a
  second: the hints and the gutter icons of the cases finished so far appear
  during a long run, not only after its last suite. The results of the previous
  run are dropped when the next one starts.
- An edit of a line a hint or a fixture block stands on forgets the record of
  that line: the hint and the block disappear at once (an undo does not bring
  them back — the run's result is gone). The `Loading...` panel next to the
  `Alt+Enter` popup is the platform's intention preview; the intentions ship a
  description, so it no longer hangs.
- The hint goes before a trailing `--` comment. A line whose code and hint do
  not fit the visible area keeps the hint above, starting in the line's own
  column — the blanks and tabs as the editor draws them. The decision is made
  without the chosen case's name, so the hint does not move when the name
  arrives a moment after the file opens. A declaration line (`function`,
  `desc`, `id = ...`) is never marked from above: that place belongs to the
  fixture block.
- When the expected value of a table comparison is one of the case's own
  fixtures (a file it opened during the run), the diff opens **that file** as
  the Expected side — editable, saving to the file itself — and renders the
  actual value in the file's order and shapes, so the diff shows the fields
  that really differ. The side is titled `Expected (<full path>)`, the window
  title is the case name; the tree's comparison panel opens the same file. The
  file is found by its content: exactly one fixture of the case must be that
  document, otherwise the diff stays a plain text pair (no guessing). The
  values are printed as JSON: quoted keys, `[...]` arrays, `null`, integral
  numbers without `.0`.
- Test files and the fixtures they read are tinted in the project view: green
  when every case that touched them passed, red when one of them failed. A
  directory is coloured by everything below it.
- Results and fixtures are runtime-only: they come from the last run, live in
  the project's workspace file and are refreshed when the next run finishes.
  The failure texts (message, expected, actual) are **not** stored there: two
  whole JSON documents per case made the workspace file huge and slow to save,
  so they live in memory for the session that produced the run — a diff after
  an IDE restart is not offered, the marks and fixtures are. The ignored mark
  is the exception — it comes from the source text and is there before any run.

## Under the hood

- `LuaTestManifest` — reads `run_tests.lua` (sections, commented-out entries).
- `LuaUnitTextDiscovery` — scans the suite files on the IDE side (no Lua
  process): declared cases, generator loops, data tables (local and required),
  `desc`/`id` row names, ignored (commented) rows, source lines.
- `LuaUnitCaseAtCaret` / `LuaUnitDataSources` — resolve the element under the
  caret (or a data row) to a case name for the gutter and the producer.
- `LuaUnitRunnerScript` — unpacks the bundled `luaunit/` scripts (they cannot
  be loaded from inside a jar) and builds the interpreter command line. The
  scripts live in `lib/luaunit-*.jar` of the plugin; when they cannot be found
  at all (a plugin installed as its single inner jar has no scripts), the run
  fails with that explanation instead of a relative path Lua cannot open.
- `emmylua_luaunit.lua` — the bundled runner: loads the test file with plain
  LuaUnit semantics, emits line-based markers (`CASE`, `SKIP`, `FAIL`, `DONE`,
  `FILE`) that the IDE parses into the tree. Its `SNAPSHOT_BEGIN`/`CHUNK`/`END`
  block carries the state of a failed case (frames, locals, upvalues, globals),
  serialized in the error handler while the stack is still alive. The block
  starts with the case's own definition (`test`: function, id, desc, file,
  line); `_G` is not serialized. The data is bounded by depth (32), entries of
  one table (1000), string length (4096), node count (100 000) and size (8 MB),
  and every cut value is marked as truncated.
- `LuaUnitSnapshot` / `LuaUnitSnapshots` — the snapshot model and its project
  store: the console parses a snapshot when it arrives, a new run replaces the
  previous states, and the state of a case is found by the same key the run
  index uses. `LuaUnitSnapshotFrames` converts a snapshot into the Emmy
  debugger's own `Stack`/`VariableValue` structures, so the Frames and Variables
  panels, the Lua value presentation and the stack filter are the debugger's,
  and `LuaUnitSnapshotProcess` is the process behind the window: there is no
  live Lua, only the captured data and the platform's default process handler.
- `emmylua_diff.lua` — attaches expected/actual values to assertion messages
  so the IDE can offer the diff viewer.
- `LuaUnitProtocol` / `LuaUnitOutputConverter` / `LuaUnitTestConsole` — the
  marker protocol, per-case state machine and the SM test tree. The finished
  cases are published into `LuaUnitRunIndex` in portions, once a second, while
  the run still goes.
- `LuaUnitRunIndex` — the run's cases as the editor reads them (last result per
  case, the case opened from the tree, the published run number).
- `LuaUnitRelatedSymbols` — the platform's "Related Symbol" entries of a line:
  the tests behind a hint, the fixtures of a declaration, the cases that used a
  fixture file. A case opened from the tree is the only entry, and a generated
  case's element is its `id`/`desc` field.
- `LuaUnitFailureInlayHints` — the failure hint itself, its suffix, the diff
  and test lists it opens, and the "Show Diff" entry of the context menu.
- `LuaUnitJson` / `LuaUnitFixtureMatch` — the JSON reader shared by the
  expected/actual dumps and the fixtures, and the content match that finds the
  one fixture a table comparison's expected value was read from.
- `LuaUnitDebugSupport` — the mobdebug session of a Debug run.

[LuaUnit]: https://github.com/bluebird75/luaunit
