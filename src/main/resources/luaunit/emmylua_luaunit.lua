-- luaunit runner used by the IDE's "LuaUnit" run configuration.
--
-- One process per test file (a "suite"). The Java side starts it in one of two
-- ways:
--
--   lua -e "<prelude>" tests/ss7/test_ss7_common.lua
--       the test file is the chunk the interpreter runs, and its own trailing
--       `os.exit(luaunit.LuaUnit.run(...))` calls this script back through
--       `LuaUnit.run`. The main chunk of the test file is still on the stack
--       while the cases run, so its top-level locals are alive and a failure
--       snapshot can read them. This is the default for a file that calls the
--       suite itself.
--
--   lua emmylua_luaunit.lua --file=tests/ss7/test_ss7_common.lua [--pattern=...]
--       the runner loads the file with `loadfile`; the file's main chunk is
--       gone before the cases run. Used for a file that does not call the
--       suite (a plain script) and as the fallback.
--
-- Everything the runner reports goes through small marker sections, each on its
-- own line; the IDE splits stdout by them:
--
--   @@EMLUA_LUAUNIT_CASE@@      <case name>    a case is about to run
--   @@EMLUA_LUAUNIT_BODY@@      <class>        setUp is over: the case's own body starts
--   @@EMLUA_LUAUNIT_FAIL@@      <json>         the current case failed
--   @@EMLUA_LUAUNIT_DONE@@      <json>         suite summary
--   @@EMLUA_LUAUNIT_FILE@@      <path>:<line>  fixture opened for reading
--   @@EMLUA_LUAUNIT_EXPECTED@@  <dump>         expected/actual values of a failure
--   @@EMLUA_LUAUNIT_ACTUAL@@    <dump>
--   @@EMLUA_LUAUNIT_SNAPSHOT_BEGIN@@  <case>   the state at the moment of a failure
--   @@EMLUA_LUAUNIT_SNAPSHOT_CHUNK@@  <text>   one chunk of the snapshot JSON
--   @@EMLUA_LUAUNIT_SNAPSHOT_END@@            the snapshot block is complete
--
-- Everything printed between the markers belongs to the current case and is
-- shown as that case's output.

local MARK = '@@EMLUA_LUAUNIT_'

-- tests/ and the project root go on package.path: test files are addressed by
-- a project-relative name and the HDA modules live in ./.
package.path = './tests/?.lua;' .. package.path .. ';./?.lua'

-- Lua 5.1 / LuaJIT compatibility: table.pack/table.unpack are 5.2+.
if not table.pack then
    table.pack = function(...)
        return { n = select('#', ...), ... }
    end
end
if not table.unpack then
    table.unpack = unpack
end

local EXPECTED_MARK = '@@EMLUA_LUAUNIT_EXPECTED@@'
local ACTUAL_MARK = '@@EMLUA_LUAUNIT_ACTUAL@@'

local realStdout = io.stdout
local realOpen = io.open
local realRequire = require

local function emit(line)
    -- Flush before the marker: the case's own print() output may still sit in
    -- the stream's buffer, and without this it would be read after the marker
    -- and land in the next case's output.
    realStdout:flush()
    realStdout:write(line, '\n')
    realStdout:flush()
end

local function emitMark(kind, payload)
    emit(MARK .. kind .. '@@' .. tostring(payload or ''))
end

-- ------------------------------------------------------------------ options

local options = {}
do
    -- Started as a script (`lua emmylua_luaunit.lua --file=...`, all arguments
    -- in arg) or as a chunk (loadfile(...)(...) -- arguments come in '...').
    local args = {}
    local n = select('#', ...)
    if n > 0 then
        for i = 1, n do
            args[#args + 1] = (select(i, ...))
        end
    elseif arg then
        for i = 1, #arg do
            args[#args + 1] = arg[i]
        end
    end
    for i = 1, #args do
        local item = tostring(args[i])
        if item:sub(1, 2) == '--' then
            local eq = item:find('=', 3, true)
            if eq then
                options[item:sub(3, eq - 1)] = item:sub(eq + 1)
            else
                options[item:sub(3)] = 'true'
            end
        end
    end
end

-- Two ways the runner is started (see the header). In the self-run mode the
-- test file is the chunk the interpreter runs and its trailing
-- `os.exit(LuaUnit.run(...))` calls the suite; in the old mode the runner
-- loads the file itself. `selfRun` is what the rest of the script branches on.
local selfRun = options.file == nil and os.getenv('EMLUA_FILE') == nil
local testFile = options.file or os.getenv('EMLUA_FILE') or (arg and arg[0])
-- A Lua pattern that selects one case of the file (LuaUnit's --pattern
-- semantics); every other case is still discovered but does not run.
local casePattern = options.pattern or os.getenv('EMLUA_PATTERN')
-- Exact case names (a rerun of the failed cases). A Lua pattern has no
-- alternation, so a list of names cannot be one pattern; the IDE joins the
-- names with \1 and the filter below compares them by equality.
local caseList = options.cases or os.getenv('EMLUA_CASES')

-- --------------------------------------------------------------- json

-- JSON is written by hand: string.format("%q") dies on bytes above 127 and the
-- dumps here are full of them, and requiring the luajson rock in every user
-- project is not an option. Values are escaped byte-safely instead.
local function quote(value)
    local s = tostring(value == nil and '' or value)
    local out = { '"' }
    for i = 1, #s do
        local b = s:byte(i)
        local ch = s:sub(i, i)
        if ch == '"' then
            out[#out + 1] = '\\"'
        elseif ch == '\\' then
            out[#out + 1] = '\\\\'
        elseif ch == '\n' then
            out[#out + 1] = '\\n'
        elseif ch == '\r' then
            out[#out + 1] = '\\r'
        elseif ch == '\t' then
            out[#out + 1] = '\\t'
        elseif b < 32 then
            out[#out + 1] = string.format('\\u%04x', b)
        else
            out[#out + 1] = ch
        end
    end
    out[#out + 1] = '"'
    return table.concat(out)
end

local function nilable(value)
    return value == nil and 'null' or quote(value)
end

-- ------------------------------------------------------------- snapshot

-- The state of the Lua stack at the moment a case fails: the reader clicks a
-- failed case long after the process is gone, so the frames, their locals and
-- upvalues and the globals (top level only) are serialized eagerly, while the
-- stack is still alive.
--
-- Everything is bounded: table depth, items per table, string length, node
-- count and total size. A value beyond a bound is reported as truncated, not
-- skipped, so the reader knows something was there.
--
-- Serialization never calls a metamethod: tables are walked with `next`, a
-- function is described from `debug.getinfo`, and a value is never converted
-- with `tostring`. Strings are escaped to pure ASCII (a non-ASCII character
-- becomes `\uXXXX`), so the chunks the IDE reassembles cannot be split inside
-- a character.

local SNAPSHOT_BEGIN_MARK = MARK .. 'SNAPSHOT_BEGIN@@'
local SNAPSHOT_CHUNK_MARK = MARK .. 'SNAPSHOT_CHUNK@@'
local SNAPSHOT_END_MARK = MARK .. 'SNAPSHOT_END@@'

-- A chunk is one emitted line: it must stay well below the platform's line
-- length limits and above the overhead of the marker section.
local SNAPSHOT_CHUNK_SIZE = 8000

local SNAPSHOT_DEPTH = tonumber(options.snapshot_depth) or 32
local SNAPSHOT_ITEMS = tonumber(options.snapshot_items) or 1000
local SNAPSHOT_STRING = tonumber(options.snapshot_string) or 4096
local SNAPSHOT_NODES = tonumber(options.snapshot_nodes) or 100000
local SNAPSHOT_BYTES = tonumber(options.snapshot_bytes) or (8 * 1024 * 1024)
-- The node count is the bound a real run hits first: three failing cases of a
-- real project took their 50 000 nodes with 2.7 MB of the 4 MB size bound.
-- The count is doubled for headroom, and the size is raised with it: 100 000
-- nodes of that shape are about 5.4 MB.
-- Top-level globals are shown by name, never expanded deeper: the global table
-- of a real project is far too large to fit into a snapshot.
local SNAPSHOT_GLOBALS = tonumber(options.snapshot_globals) or SNAPSHOT_ITEMS

-- Scripts the snapshot skips: they are the machinery around the user's code,
-- not the code whose state the reader asked for.
local SNAPSHOT_SERVICE = {
    ['emmylua_luaunit.lua'] = true,
    ['emmylua_diff.lua'] = true,
    ['luaunit.lua'] = true,
    ['mobdebug.lua'] = true
}

--- Escapes a byte string to JSON: ASCII only, invalid UTF-8 is replaced.
--- The escape is what lets the chunks be cut anywhere: no multi-byte
--- character can be split by the chunk boundary.
local function jsonQuote(value)
    local out = { '"' }
    local index = 1
    local length = #value
    while index <= length do
        local byte = value:byte(index)
        if byte == 34 then
            out[#out + 1] = '\\"'
            index = index + 1
        elseif byte == 92 then
            out[#out + 1] = '\\\\'
            index = index + 1
        elseif byte == 10 then
            out[#out + 1] = '\\n'
            index = index + 1
        elseif byte == 13 then
            out[#out + 1] = '\\r'
            index = index + 1
        elseif byte == 9 then
            out[#out + 1] = '\\t'
            index = index + 1
        elseif byte < 32 or byte == 127 then
            out[#out + 1] = string.format('\\u%04x', byte)
            index = index + 1
        elseif byte < 128 then
            out[#out + 1] = string.char(byte)
            index = index + 1
        else
            -- A code point: 2, 3 or 4 bytes of UTF-8.
            local codePoint, size
            local second = value:byte(index + 1)
            local third = value:byte(index + 2)
            local fourth = value:byte(index + 3)
            if byte >= 0xC2 and byte <= 0xDF and second and second >= 0x80 and second <= 0xBF then
                codePoint = (byte - 0xC0) * 0x40 + (second - 0x80)
                size = 2
            elseif byte >= 0xE0 and byte <= 0xEF and second and third
                and second >= 0x80 and second <= 0xBF and third >= 0x80 and third <= 0xBF
                and not (byte == 0xE0 and second < 0xA0)
                and not (byte == 0xED and second >= 0xA0) then
                codePoint = (byte - 0xE0) * 0x1000 + (second - 0x80) * 0x40 + (third - 0x80)
                size = 3
            elseif byte >= 0xF0 and byte <= 0xF4 and second and third and fourth
                and second >= 0x80 and second <= 0xBF and third >= 0x80 and third <= 0xBF
                and fourth >= 0x80 and fourth <= 0xBF
                and not (byte == 0xF0 and second < 0x90)
                and not (byte == 0xF4 and second >= 0x90) then
                codePoint = (byte - 0xF0) * 0x40000 + (second - 0x80) * 0x1000
                    + (third - 0x80) * 0x40 + (fourth - 0x80)
                size = 4
            end
            if codePoint == nil then
                -- Not UTF-8: one replacement character per bad byte, which is
                -- what the IDE's reader would do with the raw bytes anyway.
                out[#out + 1] = '\\ufffd'
                index = index + 1
            elseif codePoint <= 0xFFFF then
                out[#out + 1] = string.format('\\u%04x', codePoint)
                index = index + size
            else
                local offset = codePoint - 0x10000
                out[#out + 1] = string.format(
                    '\\u%04x\\u%04x',
                    0xD800 + math.floor(offset / 0x400),
                    0xDC00 + offset % 0x400
                )
                index = index + size
            end
        end
    end
    out[#out + 1] = '"'
    return table.concat(out)
end

--- A number as text: an integer without ".0", the rest as `tostring`.
local function numberText(value)
    if value == value and value ~= math.huge and value ~= -math.huge
        and value == math.floor(value) and value >= -1e15 and value <= 1e15 then
        return string.format('%d', value)
    end
    return tostring(value)
end

local function newSnapshotContext()
    return {
        out = {},
        size = 0,
        nodes = 0,
        seen = {},
        ids = 0,
        truncated = false
    }
end

local function append(context, text)
    context.out[#context.out + 1] = text
    context.size = context.size + #text
end

--- Every key of `table` with its value, in a stable order: numeric keys
--- first (ascending), then string keys (alphabetical), then the rest in
--- `next` order. At most `limit` pairs are collected; `total` is the real
--- count (capped, so a huge table is not walked to the end twice).
local function snapshotPairs(source, limit)
    local numeric, strings, others = {}, {}, {}
    local total = 0
    local collected = 0
    for key, value in next, source do
        total = total + 1
        if collected < limit then
            collected = collected + 1
            local kind = type(key)
            if kind == 'number' then
                numeric[#numeric + 1] = { key, value }
            elseif kind == 'string' then
                strings[#strings + 1] = { key, value }
            else
                others[#others + 1] = { key, value }
            end
        elseif total > 10000 then
            break
        end
    end
    table.sort(numeric, function(a, b) return a[1] < b[1] end)
    table.sort(strings, function(a, b) return a[1] < b[1] end)
    local pairs = {}
    for _, item in ipairs(numeric) do pairs[#pairs + 1] = item end
    for _, item in ipairs(strings) do pairs[#pairs + 1] = item end
    for _, item in ipairs(others) do pairs[#pairs + 1] = item end
    return pairs, total
end

--- One value as a JSON object. `depth` is the table nesting level: at the
--- limit a table is named by its size but its items are not written.
local function dumpValue(context, value, depth)
    if context.nodes >= SNAPSHOT_NODES or context.size >= SNAPSHOT_BYTES then
        context.truncated = true
        append(context, '{"kind":"truncated"}')
        return
    end
    context.nodes = context.nodes + 1

    local kind = type(value)
    if value == nil then
        append(context, '{"kind":"nil"}')
    elseif kind == 'boolean' then
        append(context, value and '{"kind":"boolean","value":true}' or '{"kind":"boolean","value":false}')
    elseif kind == 'number' then
        append(context, '{"kind":"number","value":' .. jsonQuote(numberText(value)) .. '}')
    elseif kind == 'string' then
        local length = #value
        local text = value
        local cut = length > SNAPSHOT_STRING
        if cut then
            text = value:sub(1, SNAPSHOT_STRING)
        end
        append(context, '{"kind":"string","value":' .. jsonQuote(text)
            .. ',"length":' .. length .. (cut and ',"truncated":true' or '') .. '}')
    elseif kind == 'table' then
        local id = context.seen[value]
        if id ~= nil then
            -- A cycle or a shared table: a reference to the node written
            -- before, never a second copy of it.
            append(context, '{"kind":"ref","id":' .. id .. '}')
            return
        end
        context.ids = context.ids + 1
        id = context.ids
        local pairs, total = snapshotPairs(value, SNAPSHOT_ITEMS)
        if depth >= SNAPSHOT_DEPTH then
            -- A table cut by the depth limit is NOT remembered: the same
            -- table met higher in the tree (a global, a local) must be
            -- written whole, not become a reference to this empty copy.
            append(context, '{"kind":"table","id":' .. id .. ',"items":[],"count":'
                .. total .. ',"truncated":true}')
            return
        end
        context.seen[value] = id
        append(context, '{"kind":"table","id":' .. id .. ',"items":[')
        local written = 0
        for _, pair in ipairs(pairs) do
            if written > 0 then
                append(context, ',')
            end
            append(context, '{"key":')
            dumpValue(context, pair[1], depth + 1)
            append(context, ',"value":')
            dumpValue(context, pair[2], depth + 1)
            append(context, '}')
            written = written + 1
        end
        append(context, '],"count":' .. total
            .. (written < total and ',"truncated":true' or '') .. '}')
    elseif kind == 'function' then
        local source = ''
        if debug and debug.getinfo then
            local ok, info = pcall(debug.getinfo, value, 'Sn')
            if ok and info then
                if info.what == 'C' then
                    -- A C function: `debug.getinfo` names no file and reports
                    -- no definition line (`=[C]`, `-1`); "native" says what it
                    -- is instead of spelling the marker out.
                    source = 'native'
                else
                    source = info.source or ''
                    if info.linedefined then
                        source = source .. ':' .. info.linedefined
                    end
                end
            end
        end
        append(context, '{"kind":"function","source":' .. jsonQuote(source) .. '}')
    else
        -- userdata, thread: named by type only. `tostring` may call a
        -- metamethod, and a snapshot must not run user code.
        append(context, '{"kind":' .. jsonQuote(kind) .. '}')
    end
end

--- The `name = value` pairs of a frame's locals, read once: the same list is
--- what the function name is looked up in, so the level is not read twice.
local function readVariables(level)
    local list = {}
    local index = 1
    while index <= 1000 do
        local ok, name, value = pcall(debug.getlocal, level, index)
        if not ok or name == nil then
            break
        end
        list[#list + 1] = { name, value }
        index = index + 1
    end
    return list
end

local function readUpvalues(func)
    local list = {}
    if func == nil then
        return list
    end
    local index = 1
    while index <= 1000 do
        local ok, name, value = pcall(debug.getupvalue, func, index)
        if not ok or name == nil then
            break
        end
        list[#list + 1] = { name, value }
        index = index + 1
    end
    return list
end

local function writeVariables(context, key, list)
    append(context, '"' .. key .. '":[')
    for index, pair in ipairs(list) do
        if index > 1 then
            append(context, ',')
        end
        append(context, '{"name":' .. jsonQuote(pair[1]) .. ',"value":')
        dumpValue(context, pair[2], 0)
        append(context, '}')
    end
    append(context, ']')
end

local function isSnapshotService(file)
    local name = file:match('[^/\\]+$') or file
    return SNAPSHOT_SERVICE[name] == true
end

local function snapshotGlobalsTable()
    if type(_G) == 'table' then
        return _G
    end
    if getfenv then
        local ok, env = pcall(getfenv, 0)
        if ok and type(env) == 'table' then
            return env
        end
    end
    return nil
end

--- The first field of `table` whose value is `func`, by name.
local function fieldName(table, func)
    if type(table) ~= 'table' then
        return nil
    end
    local seen = 0
    for key, value in next, table do
        if value == func then
            local kind = type(key)
            if kind == 'string' then
                return key
            elseif kind == 'number' then
                return '[' .. tostring(key) .. ']'
            end
        end
        seen = seen + 1
        if seen >= 256 then
            break
        end
    end
    return nil
end

-- The sources the snapshot reads a definition line from, by path.
local snapshotSources = {}

local function sourceLine(path, number)
    local cached = snapshotSources[path]
    if cached == nil then
        local file = realOpen(path, 'r')
        if file == nil then
            snapshotSources[path] = false
            return nil
        end
        local list = {}
        for line in file:lines() do
            list[#list + 1] = line
        end
        file:close()
        snapshotSources[path] = list
        cached = list
    end
    if cached == false then
        return nil
    end
    return cached[number]
end

--- The name a function was declared with, read from its own definition line:
--- `function Suite:test_x(` / `local function helper(` / `function name(`.
--- It is the last resort for a function no table holds a reference to.
local function declaredName(func)
    if debug == nil or debug.getinfo == nil then
        return nil
    end
    local ok, def = pcall(debug.getinfo, func, 'S')
    if not ok or def == nil or type(def.source) ~= 'string'
        or def.source:sub(1, 1) ~= '@' or type(def.linedefined) ~= 'number' then
        return nil
    end
    local line = sourceLine(def.source:sub(2), def.linedefined)
    if line == nil then
        return nil
    end
    -- A method first: `function Suite:test_x(`; the colon does not match
    -- the plain form below, so the order is not a matter of luck.
    local method = line:match('function%s+[%w_%.]+:([%w_]+)%s*%(')
    if method ~= nil then
        return method
    end
    local named = line:match('function%s+([%w_%.]+)%s*%(')
    if named ~= nil then
        return named
    end
    -- An anonymous function assigned to a name: `local check = function(v)`.
    -- The last segment is the name the reader knows it by.
    local assigned = line:match('([%w_%.]+)%s*=%s*function%s*%(')
    if assigned ~= nil then
        return assigned:match('([%w_]+)$') or assigned
    end
    return nil
end

--- The name of a frame's function. `debug.getinfo` leaves it empty when the
--- function was called by a value rather than by a name — and that is exactly
--- how LuaUnit calls a case (`instance[methodName](...)`). The name is then
--- taken from a table that holds the function: the frame's own `self` or a
--- local table (a method), the globals (a plain function), or the line the
--- function was declared on.
local function functionName(info, locals)
    local name = info.name
    if name ~= nil and tostring(name) ~= '' then
        return tostring(name)
    end
    local func = info.func
    if func == nil then
        return ''
    end
    for _, pair in ipairs(locals) do
        local found = fieldName(pair[2], func)
        if found ~= nil then
            return found
        end
    end
    local globals = snapshotGlobalsTable()
    local found = fieldName(globals, func)
    if found == nil and globals ~= nil then
        -- A method of a global class: the function is a field of a field.
        local seen = 0
        for _, value in next, globals do
            if type(value) == 'table' then
                found = fieldName(value, func)
                if found ~= nil then
                    break
                end
            end
            seen = seen + 1
            if seen >= 128 then
                break
            end
        end
    end
    return found or declaredName(func) or ''
end

--- The frames from the failing one upwards, with their locals and upvalues.
--- Level 1 is this function and level 2 is the function that threw; C frames
--- (the xpcall machinery) and the runner's own scripts are skipped.
local function dumpFrames(context)
    append(context, '"frames":[')
    local written = 0
    local level = 2
    while level < 200 do
        local ok, info = pcall(debug.getinfo, level, 'Slnf')
        if not ok or info == nil then
            break
        end
        local source = tostring(info.source or '')
        local file = source:sub(1, 1) == '@' and source:sub(2) or ''
        if info.what ~= 'C' and file ~= '' and not isSnapshotService(file) then
            -- The variables are read one level above this function; the
            -- pcall inside the reader does not add a level of its own.
            local locals = readVariables(level + 1)
            if written > 0 then
                append(context, ',')
            end
            local frameName = functionName(info, locals)
            -- The main chunk has no name of its own: `debug.getinfo` leaves it
            -- empty, and the reader would see the failing case's name twice.
            if info.what == 'main' then
                frameName = 'main chunk'
            end
            append(context, '{"file":' .. jsonQuote(file)
                .. ',"line":' .. (tonumber(info.currentline) or -1)
                .. ',"name":' .. jsonQuote(frameName)
                .. ',"what":' .. jsonQuote(tostring(info.what or '')) .. ',')
            writeVariables(context, 'locals', locals)
            append(context, ',')
            writeVariables(context, 'upvalues', readUpvalues(info.func))
            append(context, '}')
            written = written + 1
        end
        level = level + 1
    end
    append(context, ']')
end

--- The globals by name. `_G` is the global table itself and is skipped: it
--- only repeats every other global. The values are expanded with the same
--- depth as the locals, so a global table shows its own entries and theirs.
local function dumpGlobals(context)
    append(context, '"globals":[')
    local env = snapshotGlobalsTable()
    if env then
        local pairs, total = snapshotPairs(env, SNAPSHOT_GLOBALS)
        local written = 0
        for _, pair in ipairs(pairs) do
            if not (type(pair[1]) == 'string' and pair[1] == '_G') then
                if written > 0 then
                    append(context, ',')
                end
                append(context, '{"name":')
                dumpValue(context, pair[1], 0)
                append(context, ',"value":')
                dumpValue(context, pair[2], 0)
                append(context, '}')
                written = written + 1
            end
        end
        context.globalsTotal = total
        context.globalsWritten = written
    end
    append(context, ']')
end

-- The function of the case that is running and its declaration, as "file:line".
local currentCaseFunc = nil
local caseSource = nil

local function caseSourceParts(source)
    if type(source) ~= 'string' then
        return '', 0
    end
    local file, line = source:match('^(.*):(%d+)$')
    if file == nil then
        return '', 0
    end
    return file, tonumber(line) or 0
end

--- The method name of a case without the `test_` prefix: the id of its data
--- row (`TestSuite.test_CCR_5G` -> `CCR_5G`).
local function caseId(name)
    local method = name:match('^[^%.]+%..+$') and name:match('^[^%.]+%.(.+)$') or name
    return method:match('^test_(.+)$') or method
end

--- The doc comment above the case's declaration: the `--- ...` lines right
--- above the `function` line, deepest first.
local function caseDescription(func)
    if func == nil or debug == nil or debug.getinfo == nil then
        return ''
    end
    local ok, def = pcall(debug.getinfo, func, 'S')
    if not ok or def == nil or type(def.source) ~= 'string'
        or def.source:sub(1, 1) ~= '@' then
        return ''
    end
    local path = def.source:sub(2)
    local parts = {}
    local number = (tonumber(def.linedefined) or 0) - 1
    while number >= 1 do
        local line = sourceLine(path, number)
        if line == nil then
            break
        end
        local text = line:match('^%s*%-%-%-%s?(.*)$')
        if text ~= nil then
            table.insert(parts, 1, text)
        elseif not line:match('^%s*$') then
            break
        end
        number = number - 1
    end
    return table.concat(parts, ' ')
end

--- The whole snapshot of a failed case as one JSON line.
local function buildSnapshot(name)
    if debug == nil or debug.getinfo == nil then
        return nil
    end
    local context = newSnapshotContext()
    append(context, '{"version":1,"name":' .. jsonQuote(tostring(name or '')) .. ',')
    -- What the case is: the frame "test" of the state window reads it.
    local testFile, testLine = caseSourceParts(caseSource)
    append(context, '"test":{"function":' .. jsonQuote(tostring(name or ''))
        .. ',"id":' .. jsonQuote(caseId(tostring(name or '')))
        .. ',"desc":' .. jsonQuote(caseDescription(currentCaseFunc))
        .. ',"file":' .. jsonQuote(testFile)
        .. ',"line":' .. testLine .. '},')
    local okFrames = pcall(dumpFrames, context)
    if not okFrames then
        context.truncated = true
    end
    append(context, ',')
    local okGlobals = pcall(dumpGlobals, context)
    if not okGlobals then
        context.truncated = true
    end
    append(context, ',"truncated":' .. (context.truncated and 'true' or 'false') .. '}')
    return table.concat(context.out)
end

--- Emits the snapshot as a marker block: a begin line, the JSON split into
--- chunks, and an end line. The IDE joins the chunks back before parsing.
local function emitSnapshot(name)
    local text = buildSnapshot(name)
    if text == nil or text == '' then
        return
    end
    emit(SNAPSHOT_BEGIN_MARK .. tostring(name or ''))
    local index = 1
    while index <= #text do
        emit(SNAPSHOT_CHUNK_MARK .. text:sub(index, index + SNAPSHOT_CHUNK_SIZE - 1))
        index = index + SNAPSHOT_CHUNK_SIZE
    end
    emit(SNAPSHOT_END_MARK)
end

-- ---------------------------------------------------------------- state

-- The runner needs luaunit and the diff capture before anything else: without
-- luaunit there is nothing to run, and the diff module is packaged next to this
-- file.
-- The runner's own directory, not `arg[0]`: in the self-run mode `arg[0]` is
-- the test file, while `emmylua_diff.lua` and `luaunit.lua` sit next to this
-- script. The source of this chunk names the script itself.
local here = (arg and arg[0] or ''):match('^(.*[/\\])') or './'
do
    local ok, source = pcall(function()
        return debug.getinfo(1, 'S').source
    end)
    if ok and type(source) == 'string' and source:sub(1, 1) == '@' then
        local dir = source:sub(2):match('^(.*[/\\])')
        if dir then
            here = dir
        end
    end
end
package.path = here .. '?.lua;' .. package.path

local okDiff, diff = pcall(require, 'emmylua_diff')
if not okDiff then
    diff = { install = function() end, extract = function(text) return text, nil, nil end }
end

local okLuaUnit, lu = pcall(require, 'luaunit')
if not okLuaUnit then
    emitMark('DONE', '{"name": ' .. quote(testFile or 'lua') .. ', "error": ' .. quote('luaunit is not installed: ' .. tostring(lu))
        .. ', "cases": [], "failed": []}')
    os.exit(2)
end

-- ------------------------------------------------------ luaunit internals

-- LuaUnit 3.4's adjust_err_msg_with_iter is quadratic on large messages: it
-- retries a greedy `.*` prefixed match at every position when the expected
-- prefix is absent, and our failures are big protobuf dumps without it
-- (measured: ~56 s for one 66 KB assertion). The replacement keeps the public
-- behaviour (same statuses, same message text) with a literal pre-check and a
-- backwards scan, so it is linear. It is used from execOneFunction only, so
-- replacing the field is enough; if the internals do not look like 3.4, the
-- original is left in place instead of silently degrading.
local function patchLuaUnit(module)
    if module.__emmylua_patched then
        return
    end
    local original = module.adjust_err_msg_with_iter
    local successPrefix, skipPrefix, failurePrefix =
        module.SUCCESS_PREFIX, module.SKIP_PREFIX, module.FAILURE_PREFIX
    local nodeStatus = module.NodeStatus
    if type(original) ~= 'function' or type(successPrefix) ~= 'string'
        or type(skipPrefix) ~= 'string' or type(failurePrefix) ~= 'string'
        or type(nodeStatus) ~= 'table' then
        return
    end
    module.adjust_err_msg_with_iter = function(errMsg, iterMsg)
        if type(errMsg) ~= 'string' or iterMsg ~= nil then
            return original(errMsg, iterMsg)
        end
        if errMsg:find(successPrefix, 1, true) or errMsg:find(skipPrefix, 1, true)
            or errMsg:find(failurePrefix, 1, true) then
            return original(errMsg, iterMsg)
        end
        return errMsg, nodeStatus.ERROR
    end
    module.__emmylua_patched = true
end

pcall(patchLuaUnit, lu)

-- ------------------------------------------------------- sources of cases

-- Text lines read from a file, with a small cache: the data-entry search below
-- reads the same files several times.
local lineCache = {}

local function lines(path)
    local cached = lineCache[path]
    if cached ~= nil then
        return cached
    end
    local file = realOpen(path, 'r')
    if file == nil then
        lineCache[path] = false
        return false
    end
    local result = {}
    for line in file:lines() do
        result[#result + 1] = line
    end
    file:close()
    lineCache[path] = result
    return result
end

local function escapePattern(text)
    return (text:gsub('%p', '%%%0'))
end

-- Files where a case's data entry may live: the test file itself and the
-- modules it requires (test data is often kept in a *_data.lua module).
local dataFilesCache = {}

local function dataFilesOf(path)
    local cached = dataFilesCache[path]
    if cached ~= nil then
        return cached
    end
    local files = { path }
    local text = lines(path)
    if text then
        for _, line in ipairs(text) do
            local module = line:match("require%s*%(?%s*['\"]([^'\"]+)['\"]%s*%)?")
            if module then
                local candidate = module:gsub('%.', '/') .. '.lua'
                if realOpen(candidate, 'r') then
                    files[#files + 1] = candidate
                end
            end
        end
    end
    dataFilesCache[path] = files
    return files
end

-- Every `id = "..."` / `desc = "..."` value of a data file, with its line:
-- one pass over the file builds the map the case search reads. The values
-- often go through a gsub that turns dots into underscores, so a value is
-- reachable under its normalized name too (SY.SLR as SY_SLR).
local dataEntryCache = {}

local function dataEntries(path)
    local cached = dataEntryCache[path]
    if cached ~= nil then
        return cached
    end
    local index = {}
    local text = lines(path)
    if text then
        for number, line in ipairs(text) do
            local key = line:match("id%s*=%s*['\"]([^'\"]+)['\"]")
                or line:match("desc%s*=%s*['\"]([^'\"]+)['\"]")
            if key ~= nil then
                if index[key] == nil then
                    index[key] = number
                end
                local normalized = key:gsub('%.', '_')
                if index[normalized] == nil then
                    index[normalized] = number
                end
            end
        end
    end
    dataEntryCache[path] = index
    return index
end

-- Generated cases (built in a loop like TestSuite['test_' .. id]) all share the
-- loop line, which does not mention the case's own name. What the reader wants
-- is where the case's data came from, so for such a case the source points at
-- the `id = "..."` (or `desc = "..."`) entry of the data instead. Every
-- left-truncation of the name at '_' is a candidate, longest first.
local function dataLineOf(name, files)
    local rest = name
    while true do
        for _, file in ipairs(files) do
            local line = dataEntries(file)[rest]
            if line then
                return file, line
            end
        end
        local shorter = rest:match('^.-_(.*)$')
        if shorter == nil or shorter == '' then
            break
        end
        rest = shorter
    end
    return nil
end

--- Where every case is declared, as "file:line" or nil.
local function sourceOf(caseName, byClass)
    local className = caseName:match('^([^%.]+)%.') or caseName
    local methodName = caseName:match('^[^%.]+%.(.+)$')
    local class = byClass[className]
    if class == nil then
        return nil
    end
    local func
    if methodName == nil or lu.LuaUnit.asFunction(class) then
        func = class
    else
        func = class[methodName]
    end
    if type(func) ~= 'function' then
        return nil
    end
    local info = debug.getinfo(func, 'S')
    if info == nil or type(info.source) ~= 'string' or info.source:sub(1, 1) ~= '@'
        or type(info.linedefined) ~= 'number' then
        return nil
    end
    local file, line = info.source:sub(2), info.linedefined
    -- A static declaration names the method in its own line; a generated one is
    -- a loop line that does not, and the data entry wins over it.
    local text = lines(file)
    local declared = text and text[line]
    local method = methodName or caseName
    if declared == nil or not declared:find(method, 1, true) then
        local dataFile, dataLine = dataLineOf(method, dataFilesOf(file))
        if dataFile and tonumber(dataLine) then
            return dataFile .. ':' .. tonumber(dataLine)
        end
    end
    return file .. ':' .. tonumber(line)
end

-- ------------------------------------------------------------ discovery

local currentCase = nil
local caseFilesSeen = {}
-- The traceback of the case that is running and its failure count: the case
-- loop below increments the count, and the state of a failure is read from
-- the trace before the stack is unwound.
local caseTraceback = nil
local failed = 0

-- Fixture tracking: every file a case opens for reading, once per case, in
-- access order.
--
-- The load of a file that declares cases is not a case: the modules it
-- requires and the data they read belong to no test, and a fixture is what a
-- test reads. Those reads are collected into `loadFiles` while `loading`, and
-- the buffer is dropped once the file turns out to declare cases. A plain
-- script runs entirely on load, and for it the load IS the run: its buffer is
-- reported before DONE.
local loading = true
local loadFiles, loadFilesSeen = {}, {}

io.open = function(filename, mode)
    local handle = realOpen(filename, mode)
    local reading = mode == nil or tostring(mode):sub(1, 1) == 'r'
    if handle ~= nil and reading then
        local path = tostring(filename)
        if loading then
            if not loadFilesSeen[path] then
                loadFilesSeen[path] = true
                loadFiles[#loadFiles + 1] = path
            end
        elseif currentCase ~= nil and not caseFilesSeen[path] then
            caseFilesSeen[path] = true
            emitMark('FILE', path .. ':1')
        end
    end
    return handle
end

-- In the old mode the test file's trailing `os.exit(luaunit.LuaUnit.run(...))`
-- must neither exit nor run the suite: cases are walked one by one by
-- `runSuite` instead. The self-run mode leaves both alone — that tail is
-- exactly what starts the suite, with the main chunk of the file still alive.
local loadExit = os.exit
local luaUnitRun = lu.LuaUnit.run
if not selfRun then
    os.exit = function(code)
        error({ marker = 'os.exit', code = code }, 0)
    end
    lu.LuaUnit.run = function()
        return 0
    end
end

-- Comparators defined by a required module (`tests/test_common_core` defines
-- assertEqualsEx) must be wrapped before a script-style file's load starts
-- comparing — for such a file the load IS the run.
local function requireHook(name, ...)
    local results = table.pack(realRequire(name, ...))
    diff.install(_G, package.loaded['luaunit'])
    return table.unpack(results, 1, results.n)
end
require = requireHook

-- The traceback of a file that does not load. The message of the failing
-- assertion (with the EXPECTED/ACTUAL blocks of the diff module) comes before
-- the frames, and the IDE prints the message on its own: only the traceback is
-- kept. Unlike a case, the throwing frame here is the `main chunk` of the file
-- itself — it is the only user frame and must stay.
local function loadFailureTrace(text)
    if text == nil then
        return nil
    end
    local at = text:find('stack traceback:', 1, true)
    if at == nil then
        return nil
    end
    local kept = {}
    for line in (text:sub(at) .. '\n'):gmatch('(.-)\n') do
        local stripped = line:gsub('^%s+', '')
        local framework = stripped:find('emmylua_luaunit%.lua:', 1) ~= nil
            or stripped:find('emmylua_diff%.lua:', 1) ~= nil
            or stripped:find('/luaunit%.lua:', 1) ~= nil
            or stripped:find('^%[C%]:', 1) ~= nil
        if line:find('^stack traceback:', 1) then
            kept[#kept + 1] = line
        elseif line:find('^%s+%S', 1) and not framework then
            kept[#kept + 1] = line
        end
    end
    if #kept <= 1 then
        return nil
    end
    return table.concat(kept, '\n')
end

-- The traceback of the load: a plain script runs entirely on load, so this is
-- the only place the line that threw is named. A case has its own traceback
-- (see recordFailure); a file that does not load would otherwise show just
-- the message, with no frame of the file.
local loadTrace = nil

-- The cases and their run. In the self-run mode this is what the test file's
-- own trailing `os.exit(LuaUnit.run(...))` calls: the main chunk of the file
-- is still on the stack while the cases run, so its top-level locals are
-- alive and a failure snapshot can read them. In the old mode the runner
-- calls it after `loadfile` has returned and the file's main chunk is gone.
local function runSuite()
    -- From here on nothing is loaded: every file a case opens belongs to that
    -- case. (In the self-run mode the test file itself has already been loaded
    -- by the interpreter, and the case walk below is what reads its state.)
    loading = false
    require = realRequire
    failed = 0

    -- Cases the loaded file declares: "Class.test_method" or a plain testFunction.
    --
    -- A suite table is named by the file itself ("ABCGroup", "Tests", ...): there
    -- is no fixed "Test" prefix to look for. Every global table is walked instead,
    -- and the methods starting with "test" are what makes it a suite. `_G` itself
    -- is skipped: it holds every global, its own test functions included, and the
    -- walk would list each of them twice.
    local cases = {}
    do
        for name, value in pairs(_G) do
            if name ~= 'TEST_ENV' then
                if type(value) == 'table' and value ~= _G then
                    for methodName, method in pairs(value) do
                        if type(methodName) == 'string' and type(method) == 'function'
                            and methodName:lower():sub(1, 4) == 'test' then
                            cases[#cases + 1] = name .. '.' .. methodName
                        end
                    end
                elseif type(value) == 'function' and name:lower():sub(1, 4) == 'test' then
                    cases[#cases + 1] = name
                end
            end
        end
    end

    if #cases == 0 then
        -- Not a luaunit suite: a plain script, already executed by the load above.
        -- The load is its run, so what it read is its fixtures.
        for _, path in ipairs(loadFiles) do
            emitMark('FILE', path .. ':1')
        end
        emitMark('DONE', '{"name": ' .. quote(testFile) .. ', "cases": [' .. quote(testFile) .. '], "failed": 0}')
        return 0
    end

    -- Declaration lines of the cases; also the order the tree and the run use.
    local byClass = {}
    for _, caseName in ipairs(cases) do
        local className = caseName:match('^([^%.]+)')
        if byClass[className] == nil then
            byClass[className] = _G[className]
        end
    end

    local sources = {}
    for _, caseName in ipairs(cases) do
        sources[caseName] = sourceOf(caseName, byClass)
    end
    table.sort(cases, function(a, b)
        local sa, sb = sources[a], sources[b]
        if sa and sb and sa ~= sb then
            local fa, la = sa:match('^(.*):(%d+)$')
            local fb, lb = sb:match('^(.*):(%d+)$')
            if fa == fb and la and lb then
                return tonumber(la) < tonumber(lb)
            end
            return sa < sb
        end
        return a < b
    end)

    -- LuaUnit --pattern wording, applied to the discovered names: a case that does
    -- not match the pattern does not run. A pattern that matches nothing is an
    -- error, not a silently empty suite.
    -- The filter is a plain pattern, not anchored: the IDE generates it from a
    -- case's name, and an anchored pattern ($) would silently miss a name with a
    -- trailing character. A pattern that matches several cases runs all of them,
    -- which is the same as LuaUnit's own --pattern semantics.
    local selected = cases
    local wanted = nil
    if caseList ~= nil and caseList ~= '' then
        wanted = {}
        for name in caseList:gmatch('([^' .. string.char(1) .. ']+)') do
            wanted[name] = true
        end
    end
    if wanted ~= nil then
        local kept = {}
        for _, caseName in ipairs(cases) do
            if wanted[caseName] then
                kept[#kept + 1] = caseName
            end
        end
        if #kept == 0 then
            emitMark('FAIL', '{"name": ' .. quote(testFile) .. ', "status": "ERROR", "message": '
                .. quote('No case matches "' .. caseList .. '" (candidates: '
                    .. table.concat(cases, ', ') .. ')') .. '}')
            emitMark('DONE', '{"name": ' .. quote(testFile) .. ', "cases": [' .. quote(testFile) .. '], "failed": 1}')
            return 1
        end
        selected = kept
    elseif casePattern ~= nil and casePattern ~= '' then
        local kept = {}
        for _, caseName in ipairs(cases) do
            -- A plain find first: a case name is a literal ("Frame 958-1"), and
            -- '-', '[' or '!' in it would otherwise be read as pattern magic.
            -- The pattern find is kept as a fallback so a real Lua pattern
            -- ("test_hda_send.*") still selects a whole run of cases.
            local plain = caseName:find(casePattern, 1, true) ~= nil
            -- A pattern with a bad capture ('%1', an unbalanced '[') must not abort
            -- the whole run: it matches nothing and the plain hit decides.
            local asPattern = false
            if not plain then
                local ok, found = pcall(string.find, caseName, casePattern, 1, false)
                asPattern = ok and found ~= nil
            end
            if plain or asPattern then
                kept[#kept + 1] = caseName
            end
        end
        if #kept == 0 then
            emitMark('FAIL', '{"name": ' .. quote(testFile) .. ', "status": "ERROR", "message": '
                .. quote('No case matches pattern "' .. casePattern .. '" (candidates: '
                    .. table.concat(cases, ', ') .. ')') .. '}')
            emitMark('DONE', '{"name": ' .. quote(testFile) .. ', "cases": [' .. quote(testFile) .. '], "failed": 1}')
            return 1
        end
        selected = kept
    end

    -- ---------------------------------------------------------------- execution

    -- The Lua stack at the moment a case fails. LuaUnit pcall's the case and unwinds
    -- the stack before it reports the failure, so the case function itself is
    -- wrapped: the handler snapshots the traceback while the stack is alive and
    -- re-raises the same error value untouched.

    -- The traceback is written through realStdout: LuaUnit's own output wrapper may
    -- already own io.write, and the trace must never depend on it.
    -- Lua 5.1's xpcall takes (f, err) only and silently drops any further
    -- arguments (LuaJIT and 5.2+ pass them on), which is exactly how a class
    -- method loses its self: the case then runs with self == nil and every
    -- `function TestSuite:test_x()` dies on its first `self:...`. The call is
    -- closed over instead, the same way LuaUnit's own protectedCall does it.
    local function traced(func)
        return function(...)
            local args = table.pack(...)
            local results = table.pack(xpcall(function()
                currentCaseFunc = func
                return func(table.unpack(args, 1, args.n))
            end, function(err)
                caseTraceback = debug.traceback(tostring(err), 2)
                -- The snapshot has to be taken here: the handler runs before the
                -- stack is unwound, and after the xpcall returns there is no state
                -- left to read. A failure of the snapshot itself must never hide
                -- the case's own failure.
                if currentCase ~= nil and options.snapshot ~= 'false' then
                    local ok, err = pcall(emitSnapshot, currentCase)
                    if not ok then
                        io.stderr:write('[LuaUnit] snapshot: ' .. tostring(err) .. '\n')
                    end
                end
                return err
            end))
            if results[1] then
                return table.unpack(results, 2, results.n)
            end
            error(results[2], 0)
        end
    end

    -- The trace must not contain the EXPECTED/ACTUAL marker sections of the failure
    -- text: the IDE splits markers by line, and the message already carries them.
    -- Framework frames (LuaUnit itself, the runner, the diff module) and raw C
    -- frames are dropped too: the user wants the frames of the test they wrote.
    local function isFrameworkFrame(line)
        return line:find('/luaunit%.lua:', 1) ~= nil
            or line:find('emmylua_luaunit%.lua:', 1) ~= nil
            or line:find('emmylua_diff%.lua:', 1) ~= nil
            or line:find('%[C%]:', 1) ~= nil
            or line:find('in main chunk', 1, true) ~= nil
    end

    local function stripSections(text)
        -- The diff module writes the expected/actual block before the traceback.
        -- Cut the block out, not everything from it on: the frames still follow.
        local at = text:find(EXPECTED_MARK, 1, true)
        if at ~= nil then
            local trail = text:find('stack traceback:', at, true)
            text = trail and (text:sub(1, at - 1) .. text:sub(trail)) or text:sub(1, at - 1)
        end
        at = text:find(ACTUAL_MARK, 1, true)
        if at ~= nil then
            local trail = text:find('stack traceback:', at, true)
            text = trail and (text:sub(1, at - 1) .. text:sub(trail)) or text:sub(1, at - 1)
        end
        local kept = {}
        for line in (text .. '\n'):gmatch('(.-)\n') do
            local stripped = line:gsub('^%s+', '')
            -- Keep the "stack traceback:" header and the user frames only. The
            -- frames are indented with a tab in the stock interpreter and with
            -- spaces in some builds: accept any indentation.
            if line:find('^stack traceback:', 1) or
                (line:find('^%s+%S', 1) and not isFrameworkFrame(stripped)) then
                kept[#kept + 1] = line
            end
        end
        local result = table.concat(kept, '\n'):gsub('%s+$', '')
        -- Nothing survived the filter (a traceback of the runner's own frames
        -- only, or an unexpected format): keep the raw trace rather than lose the
        -- only pointer to the failing line.
        if result == '' or result == 'stack traceback:' then
            result = text:gsub('%s+$', '')
        end
        return result
    end

    --- A case may wrap the real error into its own message:
    --- "...:597: Test failed: NAME - <error>". The failure keeps the name, the
    --- error itself becomes the first frame of the trace (where it belongs): the
    --- TAP-style report shows it under "stack traceback:", not glued to the name.
    local function splitWrappedMessage(message)
        local at = message:find('Test failed: ', 1, true)
        if at == nil then
            return message, nil
        end
        local dash = message:find(' - ', at + #'Test failed: ', true)
        if dash == nil then
            return message, nil
        end
        return message:sub(1, dash - 1), message:sub(dash + 3)
    end

    local function startCase(name)
        currentCase = name
        caseSource = sources and sources[name] or nil
        caseFilesSeen = {}
        caseTraceback = nil
        emitMark('CASE', name)
    end

    local function recordFailure(status, err, statusTrace)
        local message, expected, actual = diff.extract(err)
        local reason
        message, reason = splitWrappedMessage(message)
        failed = failed + 1
        -- LuaUnit's own protectedCall wraps the case in xpcall and keeps the
        -- traceback of the moment the case failed, but its own stripping may leave
        -- the bare header. Our wrapper still has the full traceback, so the first
        -- one that really names a frame wins.
        local trace = ''
        if statusTrace ~= nil then
            trace = stripSections(statusTrace)
        end
        if trace == '' or trace == 'stack traceback:' then
            trace = caseTraceback and stripSections(caseTraceback) or ''
        end
        -- The wrapped error is the topmost frame: right under the header, where a
        -- TAP report puts it, not glued to the case name.
        if reason ~= nil and reason ~= '' then
            local header = 'stack traceback:'
            if trace == '' then
                trace = header .. '\n\t' .. reason
            elseif trace:sub(1, #header) == header then
                trace = header .. '\n\t' .. reason .. trace:sub(#header + 1)
            end
        end
        -- A traceback with no user frames (only "stack traceback:") adds nothing.
        if trace == 'stack traceback:' or trace == '' then
            trace = nil
        end
        emitMark('FAIL', '{"name": ' .. quote(currentCase or testFile)
            .. ', "status": ' .. quote(status)
            .. ', "message": ' .. quote(message)
            .. ', "expected": ' .. nilable(expected)
            .. ', "actual": ' .. nilable(actual)
            .. ', "trace": ' .. nilable(trace) .. '}')
    end

    local okRun, runErr = xpcall(function()
        local runner = lu.LuaUnit.new()
        runner.initFromArguments = function() end
        runner.verbosity = lu.VERBOSITY_QUIET
        runner.quitOnError = false
        runner.quitOnFailure = false
        runner.felixColorize = false
        runner.printVerbosity = false
        runner.instances = {}
        -- Silence LuaUnit's own printer: it would print a TAP summary for the whole
        -- suite while the markers are what the IDE consumes.
        if runner.setOutputType then
            pcall(runner.setOutputType, runner, 'nil')
        end

        -- LuaUnit 3.4 calls updateStatus(status) with one argument: the table
        -- protectedCall() built ({status, msg, trace}). The case a failure belongs to
        -- is the one the last CASE marker announced (a setUp/tearDown failure lands
        -- on the same case, as in LuaUnit), and LuaUnit still sees the status
        -- untouched, so its own counters stay authoritative.
        runner.updateStatus = function(self, status)
            if type(status) == 'table' and status.status ~= nil then
                if status.status == 'SKIP' then
                    -- luaunit.skip("reason"): the case is ignored, not failed.
                    emitMark('SKIP', tostring(status.msg or ''))
                elseif status.status ~= 'SUCCESS' then
                    recordFailure(status.status == 'ERROR' and 'ERROR' or 'FAIL', status.msg, status.trace)
                end
            end
            return lu.LuaUnit.updateStatus(self, status)
        end

        -- The classes are walked in the discovered order: expandClasses() would
        -- re-scan and re-sort the methods by itself.
        local instances, seen = {}, {}
        for _, caseName in ipairs(selected) do
            local className = caseName:match('^([^%.]+)')
            if not seen[className] then
                seen[className] = true
                local instance = byClass[className]
                if instance ~= nil then
                    instances[#instances + 1] = { className, instance }
                end
            end
        end

        runner:startSuite(#selected, 0)
        runner:setupSuite(instances)

        for _, caseName in ipairs(selected) do
            local className = caseName:match('^([^%.]+)')
            local methodName = caseName:match('^[^%.]+%.(.+)$')
            local instance = byClass[className]
            startCase(caseName)
            -- The body marker: everything the CASE opened before it was read by
            -- the case's setUp (LuaUnit calls it inside execOneFunction), and the
            -- IDE shows those files above the setUp method, not above the case.
            local function body(fn)
                return function(...)
                    emitMark('BODY', className or '')
                    return fn(...)
                end
            end
            if methodName == nil then
                runner:execOneFunction(nil, caseName, nil, body(traced(instance)))
            else
                runner:execOneFunction(className, methodName, instance, body(traced(instance[methodName])))
            end
            if runner.result.aborted then
                break
            end
        end

        runner:teardownSuite(instances)
        if runner.lastClassName ~= nil then
            runner:endClass()
        end
        runner:endSuite()
    end, function(err)
        return err
    end)

    currentCase = nil

    if not okRun then
        local message, expected, actual = diff.extract(tostring(runErr))
        failed = failed + 1
        emitMark('FAIL', '{"name": ' .. quote(testFile) .. ', "status": "ERROR", "message": ' .. quote(message)
            .. ', "expected": ' .. nilable(expected) .. ', "actual": ' .. nilable(actual) .. '}')
    end

    -- The cases actually run, not the whole file: a one-case run must report one
    -- case, and the IDE's tree of that run follows this list.
    local names = {}
    for _, caseName in ipairs(selected) do
        names[#names + 1] = quote(caseName)
    end
    emitMark('DONE', '{"name": ' .. quote(testFile) .. ', "cases": [' .. table.concat(names, ', ') .. '], "failed": ' .. failed .. '}')

    return failed

end

if selfRun then
    -- The interpreter runs the test file as the main chunk right after
    -- this script returns. The file's own trailing
    -- `os.exit(LuaUnit.run(...))` calls `runSuite`, and the main chunk of
    -- the file stays on the stack while the cases run: its top-level
    -- locals are readable in the snapshot of a failure.
    lu.LuaUnit.run = function() return runSuite() end
else
    -- The old mode: the runner loads the file itself and runs the suite
    -- after the load. The main chunk of the file is gone by then, so its
    -- top-level locals are not part of the state; a load error is caught
    -- here and reported as the file's own failure.
    local okLoad, loadErr = xpcall(function()
        assert(loadfile(testFile))()
    end, function(err)
        if type(err) == 'table' and err.marker == 'os.exit' then
            return err
        end
        loadTrace = debug.traceback(tostring(err), 2)
        return err
    end)
    loading = false
    require = realRequire
    os.exit = loadExit
    lu.LuaUnit.run = luaUnitRun

    if type(loadErr) == 'table' and loadErr.marker == 'os.exit' then
        okLoad = true
    elseif not okLoad then
        local message, expected, actual = diff.extract(tostring(loadErr))
        emitMark('FAIL', '{"name": ' .. quote(testFile) .. ', "status": "ERROR", "message": ' .. quote(message)
            .. ', "expected": ' .. nilable(expected) .. ', "actual": ' .. nilable(actual)
            .. ', "trace": ' .. nilable(loadFailureTrace(loadTrace)) .. '}')
        emitMark('DONE', '{"name": ' .. quote(testFile) .. ', "cases": [' .. quote(testFile) .. '], "failed": 1}')
        os.exit(1)
    end

    os.exit(runSuite())
end