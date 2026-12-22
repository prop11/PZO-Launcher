package com.pzoptimizer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * One-file report viewer: profile_<stamp>.html next to the export's JSON, with the JSON and the folded stacks inside
 * it, so it opens in any browser with no server and no internet. Tabs per section, sortable tables, the frame time
 * and memory charts, and a clickable flame graph of the Lua samples. The file is plain ASCII: anything else in mod
 * names is escaped.
 */
final class ProfilerHtml {
    private ProfilerHtml() {}

    static boolean write(File html, File json, File folded) {
        return write(html, json, folded, null);
    }

    static boolean write(File html, File json, File folded, File javaFolded) {
        try {
            String data = json.isFile() ? Files.readString(json.toPath(), StandardCharsets.UTF_8) : "{}";
            String stacks = folded != null && folded.isFile() ? Files.readString(folded.toPath(), StandardCharsets.UTF_8) : "";
            String jStacks = javaFolded != null && javaFolded.isFile() ? Files.readString(javaFolded.toPath(), StandardCharsets.UTF_8) : "";
            String page = PAGE.replace("@@DATA@@", embed(data.trim()))
                .replace("@@STACKS@@", embed(jsonString(stacks)))
                .replace("@@JAVA_STACKS@@", embed(jsonString(jStacks)));
            Files.write(html.toPath(), page.getBytes(StandardCharsets.US_ASCII));
            return true;
        } catch (Throwable t) {
            PZOLogger.warn("[ProfilerHtml] could not write the viewer: " + t);
            return false;
        }
    }

    // Safe inside a script tag, and ASCII only
    static String embed(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 64);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '<') sb.append("\\u003c");
            else if (c > 126) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }

    static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> { }
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(' ');
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    private static final String PAGE = """
<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>PZO profile</title>
<style>
body{margin:0;font:13px/1.4 Segoe UI,Arial,sans-serif;background:#16181c;color:#d8dbe0}
header{padding:12px 18px;background:#1e2127;border-bottom:1px solid #2c3038}
header h1{margin:0;font-size:17px;font-weight:600}header div{color:#8a909a;font-size:12px}
nav{display:flex;flex-wrap:wrap;gap:2px;padding:6px 12px;background:#1a1d22;border-bottom:1px solid #2c3038}
nav button{background:none;border:0;color:#a8aeb8;padding:6px 12px;cursor:pointer;border-radius:4px;font:inherit}
nav button.on{background:#2d3a4f;color:#fff}nav button:hover{color:#fff}
main{padding:14px 18px}h2{font-size:14px;margin:18px 0 6px;color:#e8eaee}
table{border-collapse:collapse;width:100%;margin-bottom:10px}
th{text-align:left;font-weight:600;color:#9aa0aa;border-bottom:1px solid #333842;padding:4px 8px;cursor:pointer;white-space:nowrap}
td{padding:3px 8px;border-bottom:1px solid #23262c;max-width:520px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
tr:hover td{background:#1f242c}td.n{text-align:right;font-variant-numeric:tabular-nums}
canvas{background:#1b1e23;border:1px solid #2c3038;border-radius:4px;display:block}
#tip{position:fixed;pointer-events:none;background:#000c;color:#fff;padding:4px 8px;border-radius:4px;font-size:12px;display:none;max-width:600px}
.dim{color:#8a909a}pre{white-space:pre-wrap;background:#1b1e23;padding:8px;border-radius:4px;border:1px solid #2c3038;font-size:12px}
.subbar{display:flex;gap:6px;margin-bottom:10px}
.subbar button{background:#1e2127;border:1px solid #333842;color:#a8aeb8;padding:4px 10px;cursor:pointer;border-radius:4px;font:inherit}
.subbar button.on{background:#2d3a4f;border-color:#5aa9ff;color:#fff}
.card{background:#1a1d22;border:1px solid #2c3038;border-radius:4px;padding:10px 14px;margin:10px 0}
</style></head><body>
<header><h1>PZO performance profile</h1><div id="sub"></div></header>
<nav id="tabs"></nav><main id="main"></main><div id="tip"></div>
<script id="data" type="application/json">@@DATA@@</script>
<script>
var D = JSON.parse(document.getElementById('data').textContent);
var STACKS = @@STACKS@@;
var JAVA_STACKS = @@JAVA_STACKS@@;
var TITLES = {S:'Frames, last 10 s',B:'Average frame (ms)',O:'Overview',W:'Frame time per second',M:'Mods',H:'Scripts',
 E:'Events and callers',P:'Spikes',X:'Lua errors',A:'Loading',LM:'Loading by mod',LH:'Loading, slowest scripts',N:'Network commands',
 G:'Garbage by mod',GT:'Lua globals',SY:'Memory now',S1:'Memory per second',S10:'Memory per 10 s',GF:'Frames with a GC',
 JS:'Stack samples',LP:'Lua samples by mod',LF:'Lua functions by self time',J:'Java samples',CO:'Profiler cost',
 BB:'Stutter recorder',K:'Stutter captures',PD:'Added twice',PG:'Handlers that keep growing',PS:'Event storms',PE:'Time in failed calls',
 PU:'Slower after an update',PT:'Lua tables that keep growing',OV:'Override chains',OL:'Override layers',HC:'Throttled scripts',
 VP:'Vehicle physics',Q:'Recording extras',CT:'Top Lua calls in frame'};
var REC_TITLES = {S:'Recording summary',B:'Average frame (ms)',C:'Scene during recording',K:'Smart FPS cap',F:'Slowest frames',
 M:'Mods',H:'Costliest scripts by mod',Q:'Recording extras',JS:'Stack samples',LP:'Lua samples by mod',
 LF:'Lua functions by self time',J:'Java samples',VP:'Vehicle physics'};
var MOD_COLS = {mod:1,top_mod:1,owner:1,mods:1};
var esc = function(s){ return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;'); };
function fmtCell(col, v){
  if (v === undefined || v === null) return '';
  if (Array.isArray(v)) v = v.join(', ');
  if (typeof v === 'string' && MOD_COLS[col]) {
    if (v === '@game') return 'Vanilla Game';
    if (v.indexOf('@game') >= 0) return v.replace(/@game\\b/g, 'Vanilla Game');
  }
  return v;
}
var tip = document.getElementById('tip');
function showTip(e, html){ tip.innerHTML = html; tip.style.display = 'block'; tip.style.left = (e.clientX + 14) + 'px'; tip.style.top = (e.clientY + 10) + 'px'; }
function hideTip(){ tip.style.display = 'none'; }
document.getElementById('sub').textContent = 'PZO ' + (D.pzo || '?') + '  |  ' + (D.hardware || '');

function groups(rows){
  var g = {}, order = [];
  (rows || []).forEach(function(r){ if (!g[r.row]) { g[r.row] = []; order.push(r.row); } g[r.row].push(r); });
  return {g: g, order: order};
}
function table(rows, title){
  var wrap = document.createElement('div');
  if (!rows.length) return wrap;
  if (title) { var h = document.createElement('h2'); h.textContent = title; wrap.appendChild(h); }
  var cols = [];
  rows.forEach(function(r){ Object.keys(r).forEach(function(k){ if (k !== 'row' && cols.indexOf(k) < 0) cols.push(k); }); });
  var t = document.createElement('table'), sortCol = null, asc = false;
  function render(){
    var list = rows.slice();
    if (sortCol) list.sort(function(a, b){ var x = a[sortCol], y = b[sortCol];
      if (typeof x === 'number' && typeof y === 'number') return asc ? x - y : y - x;
      return asc ? String(x).localeCompare(String(y)) : String(y).localeCompare(String(x)); });
    var html = '<tr>' + cols.map(function(c){ return '<th data-c="' + c + '">' + esc(c.replace(/_/g, ' ')) + (c === sortCol ? (asc ? ' ^' : ' v') : '') + '</th>'; }).join('') + '</tr>';
    list.slice(0, 2000).forEach(function(r){
      html += '<tr>' + cols.map(function(c){ var v = fmtCell(c, r[c]);
        return '<td class="' + (typeof v === 'number' ? 'n' : '') + '" title="' + esc(v).replace(/"/g, '&quot;') + '">' + esc(v) + '</td>'; }).join('') + '</tr>';
    });
    t.innerHTML = html;
    t.querySelectorAll('th').forEach(function(th){ th.onclick = function(){ var c = th.getAttribute('data-c'); asc = sortCol === c ? !asc : false; sortCol = c; render(); }; });
  }
  render(); wrap.appendChild(t); return wrap;
}
function lineChart(points, label, unit){
  var wrap = document.createElement('div');
  var h = document.createElement('h2'); h.textContent = label; wrap.appendChild(h);
  var c = document.createElement('canvas'); c.width = 1100; c.height = 200; wrap.appendChild(c);
  var x = c.getContext('2d'), max = 0;
  points.forEach(function(p){ p.v.forEach(function(v){ if (v > max) max = v; }); });
  max = max > 0 ? max * 1.1 : 1;
  var n = points.length, colors = ['#5aa9ff', '#ff8a5a', '#7bd88f'];
  x.strokeStyle = '#2c3038'; x.fillStyle = '#8a909a'; x.font = '11px sans-serif';
  for (var i = 0; i <= 4; i++) { var y = 190 - i * 45; x.beginPath(); x.moveTo(40, y); x.lineTo(1090, y); x.stroke(); x.fillText((max * i / 4).toFixed(1) + unit, 2, y + 4); }
  for (var s = 0; s < (points[0] ? points[0].v.length : 0); s++) {
    x.strokeStyle = colors[s % 3]; x.beginPath();
    points.forEach(function(p, i){ var px = 40 + (n > 1 ? i * 1050 / (n - 1) : 0), py = 190 - p.v[s] / max * 180; if (i) x.lineTo(px, py); else x.moveTo(px, py); });
    x.stroke();
  }
  c.onmousemove = function(e){ var r = c.getBoundingClientRect(), i = Math.round((e.clientX - r.left - 40) / 1050 * (n - 1));
    if (i >= 0 && i < n) showTip(e, esc(points[i].label) + ': ' + points[i].v.map(function(v){ return v.toFixed(2) + unit; }).join(' / ')); };
  c.onmouseleave = hideTip;
  return wrap;
}
function flameCanvas(raw, label, emptyMsg, hueBase){
  var wrap = document.createElement('div');
  if (!raw) { wrap.innerHTML = '<p class="dim">' + esc(emptyMsg) + '</p>'; return wrap; }
  var root = {name: 'all', v: 0, kids: {}};
  raw.split('\\n').forEach(function(line){
    var sp = line.lastIndexOf(' '); if (sp < 0) return;
    var n = parseInt(line.substring(sp + 1), 10); if (!n) return;
    var node = root; root.v += n;
    line.substring(0, sp).split(';').forEach(function(f){ var k = node.kids[f]; if (!k) k = node.kids[f] = {name: f, v: 0, kids: {}}; k.v += n; node = k; });
  });
  var h = document.createElement('h2'); h.textContent = label + ' (' + root.v + ' samples). Click a box to zoom, click the top row to zoom out.'; wrap.appendChild(h);
  var c = document.createElement('canvas'); c.width = 1200; wrap.appendChild(c);
  var x = c.getContext('2d'), focus = root, boxes = [], ROW = 18;
  function depthOf(n){ var d = 0; for (var k in n.kids) d = Math.max(d, depthOf(n.kids[k])); return d + 1; }
  function color(name){ var hsh = 0; for (var i = 0; i < name.length; i++) hsh = (hsh * 31 + name.charCodeAt(i)) | 0; return 'hsl(' + (hueBase + Math.abs(hsh) % 40) + ',65%,' + (44 + Math.abs(hsh >> 8) % 15) + '%)'; }
  function draw(){
    c.height = Math.min(4000, depthOf(focus) * ROW + 4); boxes = [];
    x.font = '11px sans-serif'; x.textBaseline = 'middle';
    (function walk(n, x0, w, d){
      if (w < 0.5) return;
      x.fillStyle = n === focus ? '#3a4a66' : color(n.name); x.fillRect(x0, d * ROW, w - 1, ROW - 1);
      boxes.push({n: n, x: x0, y: d * ROW, w: w});
      if (w > 30) { x.fillStyle = '#111'; x.save(); x.beginPath(); x.rect(x0, d * ROW, w - 2, ROW); x.clip(); x.fillText(n.name, x0 + 3, d * ROW + ROW / 2); x.restore(); }
      var kids = Object.keys(n.kids).map(function(k){ return n.kids[k]; }).sort(function(a, b){ return b.v - a.v; });
      var cx = x0; kids.forEach(function(k){ var kw = w * k.v / n.v; walk(k, cx, kw, d + 1); cx += kw; });
    })(focus, 0, c.width, 0);
  }
  function hit(e){ var r = c.getBoundingClientRect(), mx = (e.clientX - r.left) * c.width / r.width, my = (e.clientY - r.top) * c.height / r.height;
    for (var i = boxes.length - 1; i >= 0; i--) { var b = boxes[i]; if (mx >= b.x && mx < b.x + b.w && my >= b.y && my < b.y + ROW) return b.n; } return null; }
  c.onclick = function(e){ var n = hit(e); if (!n) return; focus = n === focus ? root : n; draw(); };
  c.onmousemove = function(e){ var n = hit(e); if (!n) { hideTip(); return; } showTip(e, esc(n.name) + '<br>' + n.v + ' samples, ' + (100 * n.v / root.v).toFixed(1) + '%'); };
  c.onmouseleave = hideTip;
  draw(); return wrap;
}
function flame(){
  var wrap = document.createElement('div');
  var mode = STACKS ? 'lua' : (JAVA_STACKS ? 'java' : 'lua');
  var bar = document.createElement('div'); bar.className = 'subbar';
  var body = document.createElement('div');
  function show(which){
    mode = which;
    bar.querySelectorAll('button').forEach(function(b){ b.className = b.getAttribute('data-m') === mode ? 'on' : ''; });
    body.innerHTML = ''; hideTip();
    if (mode === 'lua') body.appendChild(flameCanvas(STACKS, 'Lua flame graph', 'No Lua stack samples in this export. Turn on stack sampling (F10 System, Profiler) and record again.', 20));
    else body.appendChild(flameCanvas(JAVA_STACKS, 'Java flame graph', 'No Java stack samples in this export. Open the Hot code tab or record with stack sampling on.', 195));
  }
  [['lua','Lua flame graph'],['java','Java flame graph']].forEach(function(it){
    var b = document.createElement('button'); b.textContent = it[1]; b.setAttribute('data-m', it[0]);
    b.onclick = function(){ show(it[0]); }; bar.appendChild(b);
  });
  wrap.appendChild(bar); wrap.appendChild(body);
  show(mode);
  return wrap;
}
function renderStutters(m){
  var g = groups(live.stutters);
  if (!g.order.length) { m.innerHTML = '<p class="dim">No stutters recorded.</p>'; return; }
  g.order.forEach(function(k){ m.appendChild(table(g.g[k], TITLES[k] || k)); });
  var det = live.stutter_details || [];
  if (!det.length) return;
  var h = document.createElement('h2'); h.textContent = 'Captured stutter details (worst frames & thread stacks)'; m.appendChild(h);
  var caps = [], cur = null;
  det.forEach(function(r){
    if (r.row === 'FD') { cur = {fd: r, st: [], sf: {}, ct: []}; caps.push(cur); }
    else if (cur && r.row === 'ST') cur.st.push(r);
    else if (cur && r.row === 'SF') { if (!cur.sf[r.thread]) cur.sf[r.thread] = []; cur.sf[r.thread].push(r.frame); }
    else if (cur && r.row === 'CT') cur.ct.push(r);
  });
  caps.forEach(function(c){
    var card = document.createElement('div'); card.className = 'card';
    var fd = c.fd;
    var p = document.createElement('div');
    p.innerHTML = '<strong>Capture #' + esc(fd.capture_id) + '</strong> (' + (fd.manual ? 'manual' : 'auto') + '): '
      + '<strong>' + esc(fd.ms) + ' ms</strong> &mdash; update ' + esc(fd.update) + ' ms, chunks ' + esc(fd.chunks)
      + ' ms, Lua ' + esc(fd.lua) + ' ms (' + esc(fd.calls) + ' calls), render ' + esc(fd.render) + ' ms, other ' + esc(fd.other)
      + ' ms, GC ' + esc(fd.gc) + ' ms';
    card.appendChild(p);
    c.st.forEach(function(st){
      var d = document.createElement('div'); d.className = 'dim'; d.style.marginTop = '6px';
      d.textContent = st.thread + ' thread ' + st.state + ' in ' + st.where + ' (' + st.owner + ', ' + st.share_pct + '% of ' + st.samples + ' samples)';
      card.appendChild(d);
      var frames = c.sf[st.thread];
      if (frames && frames.length) {
        var pre = document.createElement('pre'); pre.textContent = frames.map(function(fr){ return '  at ' + fr; }).join('\\n');
        card.appendChild(pre);
      }
    });
    if (c.ct.length) card.appendChild(table(c.ct, 'Top Lua calls in this frame'));
    m.appendChild(card);
  });
}
var live = D.live || {}, rec = groups(D.recording);
var TABS = [
 ['Recording', function(m){
   if (!rec.order.length) { m.innerHTML = '<p class="dim">No recording in this export, only the live view.</p>'; return; }
   if (rec.g.T && rec.g.T[0] && rec.g.T[0].slices && rec.g.T[0].slices.length) {
     var t = rec.g.T[0], secs = +t.seconds || t.slices.length, n = t.slices.length;
     m.appendChild(lineChart(t.slices.map(function(v, i){ return {label: ((i + 0.5) * secs / n).toFixed(1) + ' s', v: [+v || 0]}; }),
       'Recording timeline (worst frame per slice, ' + secs.toFixed(1) + ' s)', ' ms'));
   }
   rec.order.forEach(function(k){ if (k !== 'T') m.appendChild(table(rec.g[k], REC_TITLES[k] || TITLES[k] || k)); }); }],
 ['Overview', function(m){
   var g = groups(live.overview);
   if (g.g.W) m.appendChild(lineChart(g.g.W.map(function(r){ return {label: r.seconds_ago + ' s ago', v: [+r.avg_ms || 0, +r.max_ms || 0]}; }), 'Frame time per second (average, worst)', ' ms'));
   g.order.forEach(function(k){ if (k !== 'W' && k !== 'Y') m.appendChild(table(g.g[k], TITLES[k] || k)); }); }],
 ['Mods', 'mods:all'], ['Scripts', 'handlers:all:total::'], ['Events', 'events:all'], ['Spikes', 'spikes'], ['Errors', 'errors'],
 ['Problems', 'problems'], ['Overrides', 'overrides'], ['Stutters', renderStutters], ['Start-up', 'loading'], ['Network', 'net'],
 ['Memory', function(m){
   var g = groups(live['memory:all']), s = groups(live.system);
   if (s.g.S1) m.appendChild(lineChart(s.g.S1.map(function(r, i){ return {label: 'second ' + (i + 1), v: [+r.heap_mb || 0]}; }), 'Heap per second', ' MB'));
   s.order.forEach(function(k){ if (k !== 'S1' && k !== 'S10') m.appendChild(table(s.g[k], TITLES[k] || k)); });
   g.order.forEach(function(k){ m.appendChild(table(g.g[k], TITLES[k] || k)); }); }],
 ['Hot code', 'java'], ['Flame graph', function(m){ m.appendChild(flame()); }]
];
var nav = document.getElementById('tabs'), main = document.getElementById('main');
function open(i){
  nav.querySelectorAll('button').forEach(function(b, j){ b.className = i === j ? 'on' : ''; });
  main.innerHTML = ''; hideTip();
  var t = TABS[i][1];
  if (typeof t === 'function') { t(main); return; }
  var g = groups(live[t]);
  if (!g.order.length) { main.innerHTML = '<p class="dim">Nothing recorded here.</p>'; return; }
  g.order.forEach(function(k){ main.appendChild(table(g.g[k], TITLES[k] || k)); });
}
TABS.forEach(function(t, i){ var b = document.createElement('button'); b.textContent = t[0]; b.onclick = function(){ open(i); }; nav.appendChild(b); });
open(rec.order.length ? 0 : 1);
</script></body></html>
""";
}
