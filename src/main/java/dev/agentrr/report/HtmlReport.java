package dev.agentrr.report;

import dev.agentrr.core.Event;
import dev.agentrr.core.Json;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Store;
import dev.agentrr.core.Timeline;
import dev.agentrr.core.Tree;
import dev.agentrr.core.Turn;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Self-contained single-file HTML timeline. All data is embedded as JSON; rendering is vanilla JS. */
public final class HtmlReport {
    private static final int MAX_TEXT = 60_000;
    private static final int MAX_DIFF = 120_000;

    private HtmlReport() {}

    public static String render(Store store, RunMeta meta) {
        List<Event> events = store.loadEvents(meta.id);
        List<Timeline.Step> steps = Timeline.build(store, meta, events);
        Timeline.Totals totals = Timeline.totals(steps, events);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("run", meta);
        data.put("totals", totals);
        List<Map<String, Object>> turns = new ArrayList<>();
        for (Timeline.Step s : steps) {
            Turn t = s.turn();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("n", s.n());
            m.put("t", s.event().t);
            m.put("dur", s.event().durationMs);
            m.put("model", t.model);
            m.put("input", t.inputTokens);
            m.put("cacheRead", t.cacheReadTokens);
            m.put("cacheWrite", t.cacheWriteTokens);
            m.put("output", t.outputTokens);
            m.put("cost", t.cost());
            m.put("stop", t.stopReason);
            m.put("msgs", t.messageCount);
            m.put("last", cap(t.lastMessage, MAX_TEXT));
            m.put("text", cap(t.text, MAX_TEXT));
            m.put("thinking", t.thinkingChars);
            m.put("error", t.error);
            m.put("replay", s.event().replay);
            m.put("summary", t.actionSummary());
            List<Map<String, String>> tools = new ArrayList<>();
            for (Turn.ToolCall tc : t.toolCalls) {
                var node = Json.parse(tc.input());
                tools.add(Map.of("name", tc.name() == null ? "?" : tc.name(),
                        "input", cap(node == null ? String.valueOf(tc.input()) : Json.pretty(node), MAX_TEXT)));
            }
            m.put("tools", tools);
            List<Map<String, String>> changes = new ArrayList<>();
            for (Tree.Change c : s.changes()) {
                changes.add(Map.of("type", String.valueOf(c.type()), "path", c.path(),
                        "stat", Timeline.changeStat(store.objects, c),
                        "diff", cap(Timeline.fileDiff(store.objects, c), MAX_DIFF)));
            }
            m.put("changes", changes);
            turns.add(m);
        }
        data.put("turns", turns);
        String json = Json.write(data).replace("</", "<\\/").replace("<!--", "<\\!--");
        return TEMPLATE.replace("__TITLE__", escape("agentrr · " + meta.label())).replace("__DATA__", json);
    }

    private static String cap(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "\n… (" + (s.length() - max) + " more chars truncated)";
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static final String TEMPLATE = """
            <!DOCTYPE html>
            <html lang="en"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>__TITLE__</title>
            <style>
            :root{--bg:#0d1014;--panel:#141920;--line:#232b36;--fg:#d9e1ea;--dim:#7d8a99;--acc:#c792ea;
              --new:#5aa9ff;--cached:#2c4a6e;--out:#f2b84b;--add:#3fb950;--del:#f85149;--mod:#d29922;
              --mono:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}
            *{box-sizing:border-box}
            body{margin:0;background:var(--bg);color:var(--fg);font:14px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif}
            header{padding:28px 32px 12px;border-bottom:1px solid var(--line)}
            h1{margin:0;font:600 20px var(--mono);letter-spacing:-.3px}
            h1 .brand{color:var(--acc)}
            .cmd{font:12.5px var(--mono);color:var(--dim);margin-top:6px;white-space:pre-wrap;word-break:break-all}
            .tiles{display:flex;flex-wrap:wrap;gap:10px;margin-top:18px}
            .tile{background:var(--panel);border:1px solid var(--line);border-radius:8px;padding:10px 14px;min-width:120px}
            .tile b{display:block;font:600 18px var(--mono)}
            .tile span{color:var(--dim);font-size:11.5px;text-transform:uppercase;letter-spacing:.6px}
            main{padding:20px 32px 60px;max-width:1280px}
            .chart{background:var(--panel);border:1px solid var(--line);border-radius:8px;padding:14px 16px 8px}
            .legend{display:flex;gap:16px;font-size:12px;color:var(--dim);margin-bottom:6px}
            .legend i{display:inline-block;width:10px;height:10px;border-radius:2px;margin-right:6px;vertical-align:-1px}
            svg .bar:hover{opacity:.8;cursor:pointer}
            .controls{display:flex;gap:12px;align-items:center;margin:22px 0 10px;color:var(--dim);font-size:13px}
            .controls input[type=search]{background:var(--panel);border:1px solid var(--line);color:var(--fg);border-radius:6px;padding:6px 10px;width:280px;font:13px var(--mono)}
            .turn{border:1px solid var(--line);border-radius:8px;margin-bottom:8px;background:var(--panel);overflow:hidden}
            .turn.flash{outline:2px solid var(--acc)}
            .row{display:grid;grid-template-columns:52px 70px 150px 130px 70px 1fr;gap:10px;padding:9px 14px;cursor:pointer;align-items:baseline;font:12.5px var(--mono)}
            .row:hover{background:#18202a}
            .n{font-weight:700}.dim{color:var(--dim)}
            .act{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
            .err{color:var(--del)}
            .chips{grid-column:3/-1;display:flex;flex-wrap:wrap;gap:6px;margin-top:2px}
            .chip{font:11.5px var(--mono);padding:1px 7px;border-radius:10px;border:1px solid var(--line);color:var(--dim)}
            .chip.A{border-color:#1f4d2a;color:var(--add)}.chip.D{border-color:#5a1f1f;color:var(--del)}.chip.M{border-color:#4d3b12;color:var(--mod)}
            .tag{font-size:11px;padding:0 6px;border-radius:4px;margin-left:4px}
            .tag.exact{background:#163a22;color:var(--add)}.tag.fuzzy{background:#3d300f;color:var(--mod)}.tag.miss{background:#4a1717;color:var(--del)}.tag.live{background:#14304f;color:var(--new)}
            .detail{display:none;border-top:1px solid var(--line);padding:6px 14px 14px}
            .turn.open .detail{display:block}
            .sec{margin-top:12px;font-size:11.5px;text-transform:uppercase;letter-spacing:.6px;color:var(--dim)}
            pre{margin:6px 0 0;background:#0a0d11;border:1px solid var(--line);border-radius:6px;padding:10px 12px;font:12.5px/1.45 var(--mono);white-space:pre-wrap;word-break:break-word;max-height:520px;overflow:auto}
            .diff .a{color:var(--add)}.diff .d{color:var(--del)}.diff .h{color:#79c0ff}
            .meta{font:12px var(--mono);color:var(--dim)}
            footer{color:var(--dim);font-size:12px;padding:0 32px 30px}
            </style></head><body>
            <header>
              <h1><span class="brand">agentrr</span> <span id="title"></span></h1>
              <div class="cmd" id="cmd"></div>
              <div class="tiles" id="tiles"></div>
            </header>
            <main>
              <div class="chart">
                <div class="legend"><span><i style="background:var(--cached)"></i>context, cached</span><span><i style="background:var(--new)"></i>context, new</span><span><i style="background:var(--out)"></i>output</span><span><i style="background:var(--acc)"></i>turn changed files</span></div>
                <svg id="chart" width="100%" height="190" role="img" aria-label="tokens per turn"></svg>
              </div>
              <div class="controls">
                <input type="search" id="q" placeholder="filter: tool, file, text…">
                <label><input type="checkbox" id="onlyFiles"> only turns that changed files</label>
                <span style="flex:1"></span>
                <a href="#" id="expand" style="color:var(--acc)">expand all</a>
              </div>
              <div id="turns"></div>
            </main>
            <footer>Generated by agentrr · costs are estimates from list prices</footer>
            <script id="data" type="application/json">__DATA__</script>
            <script>
            const D = JSON.parse(document.getElementById('data').textContent);
            const $ = (t, cls, txt) => { const e = document.createElement(t); if (cls) e.className = cls; if (txt != null) e.textContent = txt; return e; };
            const fmtTok = n => n < 1000 ? String(n) : n < 1e6 ? (n/1000).toFixed(1)+'k' : (n/1e6).toFixed(2)+'M';
            const fmtCost = c => c == null ? '—' : c < 0.01 ? '$'+c.toFixed(4) : '$'+c.toFixed(2);
            const fmtDur = ms => ms < 1000 ? ms+'ms' : ms < 60000 ? (ms/1000).toFixed(1)+'s' : Math.floor(ms/60000)+'m'+String(Math.floor(ms/1000)%60).padStart(2,'0')+'s';
            const r = D.run, T = D.totals;
            document.getElementById('title').textContent = (r.mode === 'replay' ? 'replay ' : '') + r.id + (r.name ? ' · ' + r.name : '');
            document.title = 'agentrr · ' + r.id;
            document.getElementById('cmd').textContent = (r.command ? '$ ' + r.command.join(' ') : '(proxy mode)') + '\\n' + (r.workspace || '') + (r.sourceRun ? '\\nreplay of ' + r.sourceRun : '');
            const tiles = [
              [D.turns.length, 'model turns'],
              [fmtTok(T.input + T.cacheRead + T.cacheWrite), 'context tokens'],
              [fmtTok(T.cacheRead), 'cache hits'],
              [fmtTok(T.output), 'output tokens'],
              [fmtCost(T.cost), 'est. cost'],
              [fmtDur(T.wallMs), 'wall time'],
              [D.turns.reduce((a, t) => a + t.changes.length, 0), 'file edits'],
              [r.exitCode == null ? '…' : r.exitCode, 'exit code']];
            if (r.replayStats) tiles.push([Object.entries(r.replayStats).filter(([k,v]) => v).map(([k,v]) => v+' '+k).join(' · ') || '—', 'replay matches']);
            for (const [v, l] of tiles) { const t = $('div', 'tile'); t.append($('b', null, String(v)), $('span', null, l)); document.getElementById('tiles').append(t); }

            // chart
            (function chart() {
              const svg = document.getElementById('chart'), NS = 'http://www.w3.org/2000/svg';
              const W = svg.clientWidth || 1000, H = 190, pad = 34, n = Math.max(1, D.turns.length);
              const max = Math.max(1, ...D.turns.map(t => t.input + t.cacheRead + t.cacheWrite + t.output));
              const bw = Math.max(2, (W - pad - 8) / n - 2);
              const y = v => (H - 22) * v / max;
              const el = (name, attrs) => { const e = document.createElementNS(NS, name); for (const k in attrs) e.setAttribute(k, attrs[k]); return e; };
              svg.append(el('line', {x1: pad, x2: W, y1: H - 20, y2: H - 20, stroke: '#232b36'}));
              const lab = el('text', {x: 0, y: 12, fill: '#7d8a99', 'font-size': 11, 'font-family': 'monospace'}); lab.textContent = fmtTok(max); svg.append(lab);
              D.turns.forEach((t, i) => {
                const x = pad + i * (bw + 2); let base = H - 20;
                const g = el('g', {class: 'bar'});
                for (const [v, c] of [[t.cacheRead, '#2c4a6e'], [t.input + t.cacheWrite, '#5aa9ff'], [t.output, '#f2b84b']]) {
                  const h = y(v); if (h <= 0) continue; base -= h;
                  g.append(el('rect', {x, y: base, width: bw, height: h, fill: c, rx: 1}));
                }
                if (t.changes.length) g.append(el('rect', {x, y: H - 16, width: bw, height: 4, fill: '#c792ea', rx: 1}));
                const tip = el('title', {}); tip.textContent = '#' + t.n + ' · ' + fmtTok(t.input + t.cacheRead + t.cacheWrite) + ' in · ' + fmtTok(t.output) + ' out · ' + fmtCost(t.cost) + '\\n' + t.summary;
                g.append(tip);
                g.addEventListener('click', () => focusTurn(t.n));
                svg.append(g);
              });
            })();

            function diffPre(text) {
              const pre = $('pre', 'diff');
              for (const line of text.split('\\n')) {
                const s = $('span', line.startsWith('@@') ? 'h' : line.startsWith('+') ? 'a' : line.startsWith('-') ? 'd' : null, line + '\\n');
                pre.append(s);
              }
              return pre;
            }

            const list = document.getElementById('turns');
            const cards = D.turns.map(t => {
              const card = $('div', 'turn'); card.id = 'turn-' + t.n;
              const row = $('div', 'row');
              const num = $('span', 'n', '#' + t.n);
              if (t.replay) num.append($('span', 'tag ' + t.replay, t.replay));
              row.append(num, $('span', 'dim', '+' + fmtDur(t.t)), $('span', null, (t.model || '?').replace(/^claude-/, '')),
                $('span', 'dim', fmtTok(t.input + t.cacheRead + t.cacheWrite) + ' → ' + fmtTok(t.output)),
                $('span', null, fmtCost(t.cost)), $('span', 'act' + (t.error ? ' err' : ''), t.summary));
              if (t.changes.length) {
                const chips = $('div', 'chips');
                for (const c of t.changes) chips.append($('span', 'chip ' + c.type, c.type + ' ' + c.path + '  ' + c.stat));
                row.append(chips);
              }
              const det = $('div', 'detail');
              det.append($('div', 'meta', `${t.msgs} messages in context · ${fmtDur(t.dur)} · stop: ${t.stop || '—'} · cache read ${fmtTok(t.cacheRead)} / write ${fmtTok(t.cacheWrite)}` + (t.thinking ? ` · thinking ${t.thinking} chars` : '')));
              det.append($('div', 'sec', 'last message in'), $('pre', null, t.last || '—'));
              if (t.error) det.append($('div', 'sec', 'error'), $('pre', 'err', t.error));
              if (t.text) det.append($('div', 'sec', 'model output'), $('pre', null, t.text));
              for (const tc of t.tools) det.append($('div', 'sec', 'tool call · ' + tc.name), $('pre', null, tc.input));
              for (const c of t.changes) det.append($('div', 'sec', c.type + ' ' + c.path + ' · ' + c.stat), diffPre(c.diff));
              row.addEventListener('click', () => card.classList.toggle('open'));
              card.append(row, det);
              card._hay = (t.summary + ' ' + t.text + ' ' + t.tools.map(x => x.name + x.input).join(' ') + ' ' + t.changes.map(c => c.path).join(' ')).toLowerCase();
              card._files = t.changes.length > 0;
              list.append(card);
              return card;
            });
            function applyFilter() {
              const q = document.getElementById('q').value.toLowerCase(), only = document.getElementById('onlyFiles').checked;
              for (const c of cards) c.style.display = (!q || c._hay.includes(q)) && (!only || c._files) ? '' : 'none';
            }
            document.getElementById('q').addEventListener('input', applyFilter);
            document.getElementById('onlyFiles').addEventListener('change', applyFilter);
            document.getElementById('expand').addEventListener('click', e => {
              e.preventDefault(); const open = !cards.every(c => c.classList.contains('open'));
              cards.forEach(c => c.classList.toggle('open', open)); e.target.textContent = open ? 'collapse all' : 'expand all';
            });
            function focusTurn(n) {
              const c = document.getElementById('turn-' + n); if (!c) return;
              c.style.display = ''; c.classList.add('open', 'flash'); c.scrollIntoView({behavior: 'smooth', block: 'start'});
              setTimeout(() => c.classList.remove('flash'), 1200);
            }
            if (location.hash.startsWith('#turn-')) focusTurn(+location.hash.slice(6));
            </script></body></html>
            """;
}
