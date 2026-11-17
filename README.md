# agentrr

[![CI](https://github.com/PriyanshuAnsh/agentrr/actions/workflows/ci.yml/badge.svg)](https://github.com/PriyanshuAnsh/agentrr/actions/workflows/ci.yml)

**Record/replay debugger for AI coding agents.** Like [`rr`](https://rr-project.org/), but for Claude Code, Aider, or your own agent loop.

`agentrr` sits between an agent and the model API. It records every request and streamed response, and it snapshots the workspace at every model turn. With that recording you can:

- **replay** the run offline and get the same result every time, with no API key and no cost
- **diff** two runs to find the exact turn where they diverged and why
- **bisect** a run to find the turn that broke your tests
- **view** a turn-by-turn HTML timeline with tokens, cost, tool calls and file diffs

```
$ agentrr bisect buggy --check "python3 test_stats.py"
Bisecting 20261116-140122-f640 (buggy) · 8 turns → 5 that changed files · check: python3 test_stats.py
  check start of run     fail (exit 2)  80ms
  check end of run       fail (exit 1)  78ms
  check after turn #2    fail (exit 2)  74ms
  check after turn #3    fail (exit 2)  75ms
  check after turn #4    pass  78ms
  (check first passes after turn #4; bisecting from there)
  check after turn #5    fail (exit 1)  83ms

✘ First bad turn: #5  (6 checks, last good state: after #4)
  #5   +1.8s  opus-5-5           846→177    $0.0069  write_file(stats.py)
             └ M stats.py +4 -1

Change that broke the check:
  M stats.py
    @@ -4,7 +4,10 @@
     def mean(xs):
         if not xs:
             raise ValueError("mean of empty list")
    -    return sum(xs) / len(xs)
    +    total = 0.0
    +    for x in xs:
    +        total += x
    +    return total / (len(xs) - 1)
```

## Why

Agent runs are long, they cost money, and they don't repeat the same way twice. When an agent breaks something on turn 37 of 60, you usually can't answer:

- *Which turn did the damage, and what did the model see when it did it?*
- *Is this reproducible, or did the model just sample differently?*
- *We upgraded the model or edited CLAUDE.md. Where exactly did behavior change?*

agentrr turns a run into an artifact you can inspect, replay and bisect, the same way you'd treat a failing test.

## Quick start

Requires Java 21+ and Maven.

```bash
mvn -q package            # builds target/agentrr.jar (18 tests)
export PATH="$PWD/bin:$PATH"

demo/run-demo.sh          # fully offline end-to-end demo (scripted mock API)
```

### With a real agent

```bash
cd your-project
agentrr record --name fix-auth -- claude -p "fix the failing auth test"
agentrr show fix-auth                     # timeline
agentrr show fix-auth --turn 12           # what the model saw, said, called, changed
agentrr bisect fix-auth --check "npm test" --link node_modules
agentrr replay fix-auth                   # offline, deterministic
agentrr view fix-auth --open              # HTML report
```

To wire up the agent, agentrr sets `ANTHROPIC_BASE_URL` (and `OPENAI_BASE_URL`) for the child process. No TLS interception or certificates are needed. Any agent that honors those variables works. If you already route through a gateway, agentrr picks up your existing `ANTHROPIC_BASE_URL` as its upstream.

## Commands

| Command | What it does |
|---|---|
| `record [--name N] -- <cmd>` | Run the agent behind the recording proxy. Without a command it runs in proxy mode and prints `export` lines. |
| `replay <run> [-- cmd]` | Restore the run's starting workspace into a fresh dir and re-run the agent against the recorded responses. Reports exact, fuzzy and missed matches, and whether the final workspace is byte-identical. |
| `ls` | List runs with turns, tokens, cost and exit code. |
| `show <run> [--turn N] [--json]` | Timeline, or full detail for one turn. |
| `diff <A> <B>` | Align two runs turn by turn and classify the first divergence, then diff the final workspaces. |
| `bisect <run> --check <cmd>` | Binary-search the run's workspace states for the first turn where the check fails, or, if the run took the check from failing to passing, the turn that fixed it. |
| `checkout <run> <dir> [--turn N\|--final]` | Write out the workspace as it was before any turn. |
| `view <run> [-o f.html] [--open]` | Self-contained HTML report with no external assets. |
| `mock --script f.json` | Scripted fake Anthropic API (SSE + JSON) for demos and tests. |

Run references can be an id, a unique prefix, a run name, `last`, or `last~N`.

## How it works

```
 agent ──HTTP──▶ agentrr proxy ──HTTPS──▶ api.anthropic.com
   │               │  tee: body + per-chunk timing → object store
   │               │  on each model turn: snapshot workspace → tree hash
   ▼               ▼
 workspace     .agentrr/
                 objects/ab/cdef…    gzip, content-addressed (SHA-256)
                 runs/<id>/run.json
                 runs/<id>/events.jsonl
```

- **Streaming pass-through.** Upstream SSE chunks go to the agent as they arrive and are recorded at the same time with `(offset ms, bytes)` timing. `replay --realtime` reproduces the original pacing.
- **Content-addressed snapshots.** Workspace files are stored git-style, with one blob per unique content. A stat cache on `(size, mtime)` means unchanged files are never re-read, so snapshotting on every turn costs about one `stat` per file. It respects `.gitignore` via `git ls-files` and otherwise skips `node_modules`, `target`, `.venv` and similar dirs.
- **Turn attribution.** The snapshot taken when turn *N+1* is requested, minus the snapshot at turn *N*, gives the file changes caused by turn *N*'s tool calls.
- **Request normalization.** Match keys hash a canonical (key-sorted) body after removing per-session fields (`metadata`, `user`) and replacing the workspace path, UUIDs, dates, times and temp paths. This lets a replay in `/tmp/agentrr-replay-x` match a recording made in `~/code/app`. You can add your own regexes with `--ignore` or `.agentrr/normalize.txt`.
- **Replays stay in their sandbox.** Agents like Claude Code put absolute paths in tool calls (`Edit(/home/me/app/x.py)`). Served verbatim, those would make a replay edit the original project. agentrr rewrites the recorded workspace path to the replay workdir inside tool inputs. In SSE streams a path is split across many `input_json_delta` fragments, so the fragments of each tool call are coalesced first. Prose and signed thinking blocks are served unchanged.
- **Matching ladder for replay.** `exact` (normalized body) → `fuzzy` (same endpoint, model and conversation depth; absorbs drift like a system prompt that embeds `git status`) → `live` or `miss`. On a miss the agent gets an error that points at the first differing JSON path, e.g. `diverged from recorded #7 at $.messages[12].content[0].content`.
- **Divergence classification** (`diff`):
  - *same request, different response*: the model sampled differently, or a different model or version answered.
  - *different request after identical responses*: the environment changed (tool output, files, timestamps).
- **Bisect over states, not model calls.** Only turns that changed files become states. Each state is materialized incrementally (only the deltas are applied) into a scratch dir. Rewritten files get strictly increasing mtimes, so mtime-keyed caches (`.pyc`, make, incremental compilers) never reuse output from the previous state. Pass→fail finds the culprit; fail→pass finds the fix. If tests are written mid-run, bisect scans forward to the first passing state. Exit code 125 means skip, as in `git bisect`.
- **Myers O(ND) diff** is implemented from scratch for file and response diffs.

## Security

- `x-api-key`, `authorization`, cookies and org headers are written to disk as `[redacted]`. The test suite checks that the key never appears in the store.
- The proxy binds to `127.0.0.1` only.
- Recordings **do** contain prompts, model outputs and workspace file contents. Treat `.agentrr/` like a repo checkout. It is in `.gitignore` by default.

## Cost estimates

Costs are computed from list prices for current Claude models, including cache reads and writes. Add or override prices in `.agentrr/pricing.json`:

```json
{ "gpt-x": { "input": 1.0, "output": 4.0, "cacheRead": 0.1 } }
```

Models with no price show `—` instead of a guess.

## Limitations

- Interactive sessions can't be replayed exactly, because your keystrokes aren't recorded. Use headless mode (`claude -p "..."`) for runs you want to replay.
- Tools still execute for real during replay. Commands with side effects outside the workspace (network calls, databases) will run again.
- Snapshots cover the workspace only. Files over 8 MB are skipped and listed in the tree.
- OpenAI Chat Completions is parsed for the timeline. The Responses API is recorded and replayed but only partly summarized.
- Tool-path rewriting covers Anthropic responses (streamed and not) and non-streamed OpenAI responses. Streamed OpenAI tool calls are served verbatim.

## Project layout

```
src/main/java/dev/agentrr/
  core/     Store, ObjectStore, Snapshotter, Tree, Normalizer, Turn (SSE/JSON parser),
            Timeline, LineDiff (Myers), JsonDiff, Pricing
  proxy/    Recorder (recording proxy), ReplayServer (matching ladder), Upstreams
  cli/      one class per command
  report/   HtmlReport (single-file timeline)
  mock/     MockAnthropic (scripted API)
demo/       toy_agent.py (stdlib agent), scripts, run-demo.sh
```

The only runtime dependency is Jackson. The HTTP server and client come from the JDK and run on virtual threads.

## Roadmap

- `agentrr replay --swap-model`: replay up to turn N, then go live on a different model to A/B test model upgrades on real trajectories
- Export to OpenTelemetry spans
- Redaction rules for file contents (`.env`, keys) in snapshots
- Correlate with [aiblame](../aiblame) to attribute committed lines back to the exact agent turn
