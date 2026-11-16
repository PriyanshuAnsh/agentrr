#!/usr/bin/env bash
# End-to-end agentrr demo. Fully offline: a scripted mock stands in for the Anthropic API.
#   1. record a toy agent that silently breaks the tests on one turn
#   2. bisect the run to find that turn
#   3. replay the run offline and prove it's deterministic
#   4. record a "good" run and diff the two
#   5. render the HTML report
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd -P)"
agentrr="$root/bin/agentrr"
[ -f "$root/target/agentrr.jar" ] || (cd "$root" && mvn -q package -DskipTests)

work="$(mktemp -d "${TMPDIR:-/tmp}/agentrr-demo.XXXXXX")"
export AGENTRR_HOME="$work/.agentrr"
step() { printf '\n\033[1;35m━━ %s\033[0m\n' "$*"; }
mock_pid=""
cleanup() { [ -n "$mock_pid" ] && kill "$mock_pid" 2>/dev/null || true; }
trap cleanup EXIT

start_mock() {
  cleanup
  "$agentrr" mock --script "$1" --port "$2" --delay 20 2>/dev/null &
  mock_pid=$!
  for _ in $(seq 50); do curl -s "http://127.0.0.1:$2/" >/dev/null 2>&1 && return; sleep 0.1; done
}

step "1. Record an agent run (the agent will break the tests on one turn)"
mkdir -p "$work/buggy" && cd "$work/buggy"
start_mock "$root/demo/script-buggy.json" 4101
"$agentrr" record --name buggy --anthropic-upstream http://127.0.0.1:4101 -- \
  python3 "$root/demo/toy_agent.py" "Build a small statistics module with tests"
python3 test_stats.py || echo "→ tests fail at the end of the run. Which turn broke them?"

step "2. Timeline"
"$agentrr" show buggy

step "3. Bisect: find the turn that broke 'python3 test_stats.py'"
"$agentrr" bisect buggy --check "python3 test_stats.py" || true

step "4. Replay offline (mock API is now stopped: zero network, zero cost)"
cleanup; mock_pid=""
"$agentrr" replay buggy --name buggy-replay

step "5. Record a run where the model got it right, then diff"
mkdir -p "$work/good" && cd "$work/good"
start_mock "$root/demo/script-good.json" 4102
"$agentrr" record --name good --anthropic-upstream http://127.0.0.1:4102 -- \
  python3 "$root/demo/toy_agent.py" "Build a small statistics module with tests" >/dev/null 2>&1
"$agentrr" diff good buggy --no-files || true

step "6. HTML report"
"$agentrr" ls
"$agentrr" view buggy -o "$work/report.html"
echo "Open it: open $work/report.html"
