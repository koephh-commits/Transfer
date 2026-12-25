// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/**
 * The single page a browser gets. Deliberately plain: no frameworks, no external requests,
 * ES5 only (old Android browsers), works with the strict CSP the server sends.
 * Do not use the dollar sign inside this raw string (Kotlin would read it as a template).
 *
 * It mirrors the app's own screens: what the phone offers is a "choose what to receive" list (everything ticked,
 * untick what you do not want), and every transfer, in either direction, is shown like the app's progress screen:
 * one main bar on top (whole size, speed, time left) and every file under it with its own bar and a tick when it is in.
 * Downloads go through the browser's own download manager, so their progress is read from the phone (api/status);
 * uploads report their own progress.
 */
object BrowserPage {
    val html: String = """<!DOCTYPE html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>نقل سريع</title>
<style>
:root{--bg:#f4f6fb;--card:#fff;--text:#14213d;--muted:#5c677d;--primary:#1565c0;--onp:#fff;--ok:#2e7d32;--err:#c62828;--line:#e3e8f0}
@media(prefers-color-scheme:dark){:root{--bg:#0f1720;--card:#18222e;--text:#e8eef6;--muted:#9fb0c3;--primary:#64b5f6;--onp:#0d1b2a;--ok:#81c784;--err:#ef9a9a;--line:#263445}}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--text);font:16px/1.6 system-ui,-apple-system,"Segoe UI",Roboto,"Noto Naskh Arabic",Tahoma,sans-serif}
.wrap{max-width:640px;margin:0 auto;padding:20px 16px 48px}
.top{text-align:center;margin:12px 0 4px}
.logo{font-size:44px;line-height:1.2}
h1{font-size:22px;margin:4px 0 2px}
h2{font-size:17px;margin:0 0 10px}
.card{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:16px;margin-top:16px}
.muted{color:var(--muted);font-size:14px}
.ok{color:var(--ok)}
.err{color:var(--err)}
#state{text-align:center;margin-top:8px;min-height:24px}
.btn{display:inline-block;border:0;border-radius:12px;padding:10px 18px;font:inherit;font-weight:600;background:var(--primary);color:var(--onp);cursor:pointer;text-decoration:none}
.btn.sec{background:transparent;color:var(--primary);border:1px solid var(--primary)}
.btn[disabled]{opacity:.45;cursor:default}
.row{display:flex;align-items:center;gap:12px;padding:10px 0;border-top:1px solid var(--line)}
.row:first-child{border-top:0}
.name{flex:1;min-width:0;word-break:break-word}
.meta{font-size:13px;color:var(--muted)}
.meta.ok{color:var(--ok)}
.meta.err{color:var(--err)}
.act{flex:none;min-width:48px;text-align:center}
.mk{font-size:22px;font-weight:700}
.chk{width:20px;height:20px;flex:none;accent-color:var(--primary)}
.x{flex:none;border:0;background:transparent;color:var(--err);font-size:20px;line-height:1;cursor:pointer;padding:6px 10px;border-radius:10px}
.sel{display:flex;align-items:center;gap:10px;padding-bottom:10px;border-bottom:1px solid var(--line)}
.sel label{flex:1;min-width:0;cursor:pointer}
.hrow{display:flex;justify-content:space-between;align-items:baseline;gap:8px}
.drop{border:2px dashed var(--line);border-radius:16px;padding:28px 12px;text-align:center;cursor:pointer}
.drop.over{border-color:var(--primary)}
.bar{height:8px;border-radius:4px;background:var(--line);overflow:hidden;margin-top:6px}
.bar.big{height:12px;border-radius:6px;margin-top:10px}
.bar i{display:block;height:100%;width:0;background:var(--primary);transition:width .25s}
.bar.done i{background:var(--ok)}
.bar.bad i{background:var(--err)}
.hidden{display:none}
.note{margin-top:22px;text-align:center}
</style>
</head>
<body>
<div class="wrap">
  <div class="top"><div class="logo">📲</div><h1>نقل سريع</h1><div class="muted">مشاركة الملفات مع هذا الجهاز</div></div>
  <div id="state" class="muted">جارٍ التحميل…</div>
  <noscript><div class="card err">يلزم تفعيل JavaScript في المتصفح لاستخدام هذه الصفحة.</div></noscript>

  <div id="hdr" class="card hidden">
    <div class="hrow"><b id="hTitle">جارٍ النقل</b><span id="hPct" class="muted">0%</span></div>
    <div id="hBar" class="bar big"><i id="hFill"></i></div>
    <div class="meta" style="margin-top:8px"><span id="hSize"></span></div>
    <div class="meta" id="hCount"></div>
  </div>

  <div id="dl" class="card hidden">
    <h2>ملفات جاهزة للاستلام</h2>
    <div class="sel">
      <input id="selAll" class="chk" type="checkbox" checked>
      <label for="selAll" id="selInfo">تحديد الكل</label>
      <button id="recv" class="btn" type="button">استلام المحدد</button>
    </div>
    <div id="files"></div>
  </div>

  <div id="up" class="card hidden">
    <h2>إرسال ملفات إلى هذا الجهاز</h2>
    <div id="drop" class="drop"><div style="font-size:34px">📤</div><div>اضغط لاختيار الملفات أو اسحبها إلى هنا</div></div>
    <input id="pick" type="file" multiple class="hidden">
    <div id="queue"></div>
  </div>

  <div class="note muted">هذه الصفحة غير مشفّرة، استخدمها على شبكة تثق بها فقط.</div>
</div>
<script>
(function () {
  var base = location.pathname;
  if (base.charAt(base.length - 1) !== '/') base += '/';
  var sid = '';
  var LRM = '\u200E';
  var WAIT_MS = 20000;   // a download the browser never started (blocked, cancelled) stops counting after this

  function byId(id) { return document.getElementById(id); }
  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text) e.textContent = text;
    return e;
  }
  function now() { return new Date().getTime(); }
  function say(text, cls) { var s = byId('state'); s.textContent = text; s.className = 'muted ' + (cls || ''); }
  function fmt(n) {
    var units = ['B', 'KB', 'MB', 'GB'], i = 0;
    while (n >= 1024 && i < 3) { n /= 1024; i++; }
    return (i ? n.toFixed(1) : String(Math.round(n))) + ' ' + units[i];
  }
  function pct(a, b) { return b > 0 ? Math.min(100, Math.floor(a * 100 / b)) : 100; }
  function eta(sec) {
    if (!isFinite(sec) || sec < 0) return '';
    sec = Math.round(sec);
    if (sec < 60) return sec + ' ثانية';
    if (sec < 3600) return Math.round(sec / 60) + ' دقيقة';
    return Math.floor(sec / 3600) + ' ساعة و' + Math.round((sec % 3600) / 60) + ' دقيقة';
  }
  function call(method, url, body, done, fail, progress) {
    var x = new XMLHttpRequest();
    x.open(method, url, true);
    x.onload = function () { done(x); };
    x.onerror = function () { if (fail) fail(); };
    if (progress && x.upload) x.upload.onprogress = progress;
    x.send(body);
    return x;
  }

  // ---------------------------------------------------------------- connection

  function join() {
    say('جارٍ الاتصال بالجهاز…');
    call('POST', base + 'api/join', null, function (x) {
      if (x.status !== 200) { say('تعذّر الاتصال، أعد تحميل الصفحة.', 'err'); return; }
      sid = JSON.parse(x.responseText).sid;
      say('بانتظار موافقة صاحب الجهاز… اطلب منه الضغط على «سماح»');
      poll(0);
    }, function () { say('تعذّر الوصول إلى الجهاز، تأكد أنك على نفس الشبكة.', 'err'); });
  }

  function poll(fails) {
    call('GET', base + 'api/status?sid=' + sid, null, function (x) {
      if (x.status !== 200) { say('انتهت الجلسة، أعد تحميل الصفحة.', 'err'); return; }
      var s = JSON.parse(x.responseText);
      if (s.state === 'approved') { ready(s); }
      else if (s.state === 'denied') { say('رفض صاحب الجهاز الاتصال.', 'err'); }
      else { setTimeout(function () { poll(0); }, 1000); }
    }, function () {
      if (fails < 5) setTimeout(function () { poll(fails + 1); }, 2000);
      else say('انقطع الاتصال بالجهاز.', 'err');
    });
  }

  var seenCount = -1, upReady = false;
  var info = {};   // file index -> what the phone has sent of it to this browser: { d: bytes, st: 0 stopped / 1 running / 2 complete }

  function ready(s) {
    say('تم الاتصال ✓', 'ok');
    refresh(s);
    setTimeout(function () { watch(0); }, 1500);
  }
  function refresh(s) {
    var arr = s.dl || [];
    for (var k = 0; k < arr.length; k++) info[arr[k][0]] = { d: arr[k][1], st: arr[k][3] };
    if (s.download && s.count !== seenCount) {
      seenCount = s.count;
      byId('dl').className = 'card';
      loadFiles();
    }
    if (s.upload && !upReady) { upReady = true; byId('up').className = 'card'; initUpload(); }
    render();
  }
  // Looks at the phone every second while something moves (progress of the downloads), every few seconds otherwise
  // (the phone's owner can add files while this page is open).
  function watch(fails) {
    call('GET', base + 'api/status?sid=' + sid, null, function (x) {
      if (x.status !== 200) { say('انتهت الجلسة، أعد تحميل الصفحة.', 'err'); return; }
      var s = JSON.parse(x.responseText);
      if (s.state === 'denied') { say('قطع صاحب الجهاز الاتصال.', 'err'); return; }
      say('تم الاتصال ✓', 'ok');
      refresh(s);
      setTimeout(function () { watch(0); }, moving() ? 1000 : 3000);
    }, function () {
      if (fails < 5) { setTimeout(function () { watch(fails + 1); }, 3000); }
      else { say('انقطع الاتصال بالجهاز.', 'err'); }
    });
  }

  // ---------------------------------------------------------------- what to receive (the phone's files)

  var dl = [];

  function loadFiles() {
    call('GET', base + 'api/files?sid=' + sid, null, function (x) {
      var list = JSON.parse(x.responseText).files, box = byId('files');
      if (list.length < dl.length) { box.textContent = ''; dl = []; }
      for (var i = dl.length; i < list.length; i++) addDl(list[i], box);
      render();
    });
  }

  function addDl(f, box) {
    var it = { i: f.i, n: f.n, s: f.s, waiting: false, counted: false, at: 0 };
    var row = el('div', 'row');
    it.cb = el('input', 'chk');
    it.cb.type = 'checkbox';
    it.cb.checked = true;
    it.cb.onchange = updateSel;
    var main = el('div', 'name');
    it.meta = el('div', 'meta');
    it.bar = el('div', 'bar hidden');
    it.fill = el('i');
    it.bar.appendChild(it.fill);
    main.appendChild(el('div', '', f.n));
    main.appendChild(it.meta);
    main.appendChild(it.bar);
    var act = el('div', 'act');
    it.a = el('a', 'btn sec', 'تحميل');
    it.a.href = base + 'dl/' + f.i + '?sid=' + sid;
    it.a.setAttribute('download', f.n);
    it.a.onclick = function () {
      if (it.waiting) return true;   // started by "receive the selected": already counted
      var st = dlState(it).st;
      if (st === 'idle' || st === 'stop') { beginBatch(); request(it); render(); }
      return true;
    };
    it.mk = el('span', 'mk ok hidden', '✓');
    act.appendChild(it.a);
    act.appendChild(it.mk);
    row.appendChild(it.cb);
    row.appendChild(main);
    row.appendChild(act);
    box.appendChild(row);
    dl.push(it);
  }

  // what this browser has of file [it]: idle (not asked), wait (asked, the phone has not seen it yet), run, done, stop (broke off)
  function dlState(it) {
    var p = info[it.i];
    if (p && p.st === 2) { it.waiting = false; return { st: 'done', done: it.s }; }
    if (p && p.st === 1) { it.waiting = false; return { st: 'run', done: Math.min(p.d, it.s) }; }
    if (it.waiting && now() - it.at < WAIT_MS) return { st: 'wait', done: p ? Math.min(p.d, it.s) : 0 };
    if (it.waiting) { it.waiting = false; if (!p) it.counted = false; }
    if (p) return { st: 'stop', done: Math.min(p.d, it.s) };
    return { st: 'idle', done: 0 };
  }

  function request(it) {
    it.waiting = true;
    it.counted = true;
    it.at = now();
    it.cb.checked = false;
  }

  function startSelected() {
    var k = 0;
    beginBatch();
    for (var i = 0; i < dl.length; i++) {
      var it = dl[i];
      if (!it.cb.checked || it.cb.disabled) continue;
      request(it);
      (function (item, delay) {
        setTimeout(function () { item.waiting = true; item.at = now(); item.a.click(); }, delay);
      })(it, k * 800);
      k++;
    }
    render();
  }

  function updateSel() {
    var n = 0, bytes = 0, enabled = 0;
    for (var i = 0; i < dl.length; i++) {
      var it = dl[i];
      if (it.cb.disabled) continue;
      enabled++;
      if (it.cb.checked) { n++; bytes += it.s; }
    }
    byId('selAll').checked = enabled > 0 && n === enabled;
    byId('selAll').disabled = enabled === 0;
    byId('selInfo').textContent = n ? (n + ' ملف محدد · ' + LRM + fmt(bytes) + LRM) : (enabled ? 'لم تحدد أي ملف' : 'لا توجد ملفات للاستلام');
    byId('recv').disabled = n === 0;
  }

  function paintDl(it) {
    var st = dlState(it), pc = pct(st.done, it.s), size = LRM + fmt(it.s) + LRM, text = size, cls = 'meta';
    if (st.st === 'done') { text = size + ' · ✓ تم الاستلام'; cls = 'meta ok'; }
    else if (st.st === 'run') { text = LRM + fmt(st.done) + ' / ' + fmt(it.s) + LRM + ' · ' + pc + '%'; }
    else if (st.st === 'wait') { text = size + ' · بانتظار بدء التحميل في المتصفح…'; }
    else if (st.st === 'stop') { text = size + ' · توقف عند ' + pc + '%'; cls = 'meta err'; }
    it.meta.textContent = text;
    it.meta.className = cls;
    it.bar.className = 'bar' + (st.st === 'idle' ? ' hidden' : '') + (st.st === 'done' ? ' done' : '') + (st.st === 'stop' ? ' bad' : '');
    it.fill.style.width = (st.st === 'done' ? 100 : pc) + '%';
    var busy = st.st === 'run' || st.st === 'wait';
    it.cb.disabled = busy || st.st === 'done';
    if (st.st === 'done') it.cb.checked = false;
    it.a.style.display = st.st === 'done' ? 'none' : '';
    it.a.style.visibility = busy ? 'hidden' : 'visible';
    it.a.textContent = st.st === 'stop' ? 'إعادة' : 'تحميل';
    it.mk.className = st.st === 'done' ? 'mk ok' : 'mk ok hidden';
    return st;
  }

  // ---------------------------------------------------------------- what to send (files from this browser)

  var ups = [], uBusy = false;

  function initUpload() {
    var drop = byId('drop'), pick = byId('pick');
    drop.onclick = function () { pick.click(); };
    pick.onchange = function () { addUp(pick.files); pick.value = ''; };
    drop.ondragover = function (e) { e.preventDefault(); drop.className = 'drop over'; };
    drop.ondragleave = function () { drop.className = 'drop'; };
    drop.ondrop = function (e) { e.preventDefault(); drop.className = 'drop'; addUp(e.dataTransfer.files); };
  }

  function addUp(files) {
    beginBatch();
    for (var i = 0; i < files.length; i++) {
      var f = files[i];
      var u = { file: f, size: f.size, loaded: 0, state: 'queued', counted: true, reason: '', xhr: null };
      var row = el('div', 'row');
      var main = el('div', 'name');
      u.meta = el('div', 'meta');
      u.bar = el('div', 'bar');
      u.fill = el('i');
      u.bar.appendChild(u.fill);
      main.appendChild(el('div', '', f.name));
      main.appendChild(u.meta);
      main.appendChild(u.bar);
      u.x = el('button', 'x', '✕');
      u.x.type = 'button';
      u.x.title = 'إلغاء';
      u.x.onclick = (function (job) { return function () { cancelUp(job); }; })(u);
      row.appendChild(main);
      row.appendChild(u.x);
      byId('queue').appendChild(row);
      ups.push(u);
    }
    render();
    nextUp();
  }

  function nextUp() {
    if (uBusy) return;
    var u = null;
    for (var i = 0; i < ups.length; i++) { if (ups[i].state === 'queued') { u = ups[i]; break; } }
    if (!u) { render(); return; }
    uBusy = true;
    u.state = 'run';
    var last = 0;
    u.xhr = call('PUT', base + 'up?sid=' + sid + '&name=' + encodeURIComponent(u.file.name), u.file, function (x) {
      if (u.state === 'cancel') return;
      uBusy = false;
      u.xhr = null;
      if (x.status === 200) { u.state = 'done'; u.loaded = u.size; }
      else {
        u.state = 'fail';
        u.reason = x.status === 413 ? 'الملف كبير جداً' : (x.status === 403 ? 'لم يعد الإرسال مسموحاً' : 'تعذّر الإرسال');
      }
      render();
      nextUp();
    }, function () {
      if (u.state === 'cancel') return;
      uBusy = false;
      u.xhr = null;
      u.state = 'fail';
      u.reason = 'انقطع الاتصال';
      render();
      nextUp();
    }, function (e) {
      if (!e.lengthComputable) return;
      u.loaded = Math.min(e.loaded, u.size);
      var t = now();
      if (t - last > 250) { last = t; render(); }
    });
    render();
  }

  function cancelUp(u) {
    if (u.state !== 'queued' && u.state !== 'run') return;
    if (!window.confirm('هل أنت متأكد من إلغاء هذا الملف؟')) return;
    if (u.state !== 'queued' && u.state !== 'run') return;   // it finished while the question was open
    var running = u.state === 'run';
    u.state = 'cancel';
    if (running && u.xhr) {
      try { u.xhr.abort(); } catch (e) { }
      u.xhr = null;
      uBusy = false;
    }
    render();
    if (running) nextUp();
  }

  function paintUp(u) {
    var pc = pct(u.loaded, u.size), size = LRM + fmt(u.size) + LRM, text = size, cls = 'meta', bar = 'bar';
    if (u.state === 'queued') { text = size + ' · في الانتظار'; }
    else if (u.state === 'run') { text = LRM + fmt(u.loaded) + ' / ' + fmt(u.size) + LRM + ' · ' + pc + '%'; }
    else if (u.state === 'done') { text = size + ' · ✓ تم الإرسال'; cls = 'meta ok'; bar = 'bar done'; }
    else if (u.state === 'fail') { text = size + ' · ✗ ' + u.reason; cls = 'meta err'; bar = 'bar bad'; }
    else { text = size + ' · أُلغي'; cls = 'meta err'; bar = 'bar bad'; }
    u.meta.textContent = text;
    u.meta.className = cls;
    u.bar.className = bar;
    u.fill.style.width = (u.state === 'done' ? 100 : pc) + '%';
    u.x.style.display = (u.state === 'queued' || u.state === 'run') ? '' : 'none';
  }

  // ---------------------------------------------------------------- the main bar (both directions together)

  function moving() {
    var i;
    for (i = 0; i < dl.length; i++) { var s = dlState(dl[i]).st; if (s === 'run' || s === 'wait') return true; }
    for (i = 0; i < ups.length; i++) { if (ups[i].state === 'queued' || ups[i].state === 'run') return true; }
    return false;
  }

  // a new batch starts the main bar from zero, but only once the previous one has stopped moving
  var samples = [];
  function beginBatch() {
    if (moving()) return;
    var i;
    for (i = 0; i < dl.length; i++) dl[i].counted = false;
    for (i = 0; i < ups.length; i++) ups[i].counted = false;
    samples = [];
  }

  function render() {
    var total = 0, done = 0, items = 0, finished = 0, bad = 0, busy = 0, i;
    for (i = 0; i < dl.length; i++) {
      var it = dl[i], st = paintDl(it);
      if (!it.counted) continue;
      items++;
      total += it.s;
      done += st.done;
      if (st.st === 'done') finished++;
      else if (st.st === 'stop') bad++;
      else if (st.st === 'run' || st.st === 'wait') busy++;
    }
    for (i = 0; i < ups.length; i++) {
      var u = ups[i];
      paintUp(u);
      if (!u.counted || u.state === 'cancel') continue;
      items++;
      total += u.size;
      if (u.state === 'done') { done += u.size; finished++; }
      else {
        done += u.loaded;
        if (u.state === 'fail') bad++; else busy++;
      }
    }
    updateSel();

    var h = byId('hdr');
    if (!items) { h.className = 'card hidden'; samples = []; return; }
    h.className = 'card';
    var t = now();
    if (busy) {
      if (!samples.length || t - samples[samples.length - 1][0] >= 250) samples.push([t, done]);
      while (samples.length > 2 && t - samples[0][0] > 6000) samples.shift();
    } else {
      samples = [];
    }
    var speed = 0;
    if (samples.length > 1) {
      var a0 = samples[0], a1 = samples[samples.length - 1];
      if (a1[0] - a0[0] >= 1000) speed = (a1[1] - a0[1]) * 1000 / (a1[0] - a0[0]);
    }
    var p = pct(done, total);
    byId('hTitle').textContent = busy ? 'جارٍ النقل' : (bad ? 'انتهى وبعض الملفات لم تكتمل' : 'اكتمل النقل ✓');
    byId('hPct').textContent = p + '%';
    byId('hFill').style.width = p + '%';
    byId('hBar').className = 'bar big' + (busy ? '' : (bad ? ' bad' : ' done'));
    byId('hSize').textContent = LRM + fmt(done) + ' / ' + fmt(total) + LRM;
    var line = finished + ' من ' + items + ' ملف';
    if (busy && speed > 0) line += ' · ' + LRM + fmt(speed) + '/ث' + LRM + ' · المتبقي ' + eta((total - done) / speed);
    byId('hCount').textContent = line;
  }

  byId('recv').onclick = startSelected;
  byId('selAll').onchange = function () {
    var on = byId('selAll').checked;
    for (var i = 0; i < dl.length; i++) { if (!dl[i].cb.disabled) dl[i].cb.checked = on; }
    updateSel();
  };

  join();
})();
</script>
</body>
</html>
"""

    /** The same page for a browser that isn't set to Arabic. */
    val englishHtml: String by lazy { english.fold(html) { page, (arabic, text) -> page.replace(arabic, text) } }

    private val english: List<Pair<String, String>> get() = listOf(
        "<html lang=\"ar\" dir=\"rtl\">" to "<html lang=\"en\" dir=\"ltr\">",
        "<title>نقل سريع</title>" to "<title>Transfer</title>",
        "<h1>نقل سريع</h1>" to "<h1>Transfer</h1>",
        "مشاركة الملفات مع هذا الجهاز" to "Share files with this device",
        ">جارٍ التحميل…<" to ">Loading…<",
        "يلزم تفعيل JavaScript في المتصفح لاستخدام هذه الصفحة." to "Enable JavaScript in your browser to use this page.",
        "<b id=\"hTitle\">جارٍ النقل</b>" to "<b id=\"hTitle\">Transferring</b>",
        "<h2>ملفات جاهزة للاستلام</h2>" to "<h2>Files ready to receive</h2>",
        "for=\"selAll\" id=\"selInfo\">تحديد الكل<" to "for=\"selAll\" id=\"selInfo\">Select all<",
        ">استلام المحدد<" to ">Receive selected<",
        "<h2>إرسال ملفات إلى هذا الجهاز</h2>" to "<h2>Send files to this device</h2>",
        "اضغط لاختيار الملفات أو اسحبها إلى هنا" to "Tap to choose files or drag them here",
        "هذه الصفحة غير مشفّرة، استخدمها على شبكة تثق بها فقط." to "This page is not encrypted, use it only on a network you trust.",
        "return sec + ' ثانية';" to "return sec + ' s';",
        "return Math.round(sec / 60) + ' دقيقة';" to "return Math.round(sec / 60) + ' min';",
        "+ ' ساعة و' + Math.round((sec % 3600) / 60) + ' دقيقة';" to "+ ' h ' + Math.round((sec % 3600) / 60) + ' min';",
        "'جارٍ الاتصال بالجهاز…'" to "'Connecting to the device…'",
        "'تعذّر الاتصال، أعد تحميل الصفحة.'" to "'Couldn’t connect, reload the page.'",
        "'بانتظار موافقة صاحب الجهاز… اطلب منه الضغط على «سماح»'" to "'Waiting for the owner’s approval… ask them to tap “Allow”'",
        "'تعذّر الوصول إلى الجهاز، تأكد أنك على نفس الشبكة.'" to "'Couldn’t reach the device, make sure you are on the same network.'",
        "'انتهت الجلسة، أعد تحميل الصفحة.'" to "'Session expired, reload the page.'",
        "'رفض صاحب الجهاز الاتصال.'" to "'The owner declined the connection.'",
        "'انقطع الاتصال بالجهاز.'" to "'Lost connection to the device.'",
        "'تم الاتصال ✓'" to "'Connected ✓'",
        "'قطع صاحب الجهاز الاتصال.'" to "'The owner ended the connection.'",
        "'btn sec', 'تحميل')" to "'btn sec', 'Download')",
        "' ملف محدد · '" to "' files selected · '",
        "'لم تحدد أي ملف'" to "'No files selected'",
        "'لا توجد ملفات للاستلام'" to "'No files to receive'",
        "' · ✓ تم الاستلام'" to "' · ✓ Received'",
        "' · بانتظار بدء التحميل في المتصفح…'" to "' · waiting for the browser to start the download…'",
        "' · توقف عند '" to "' · stopped at '",
        "'إعادة' : 'تحميل'" to "'Retry' : 'Download'",
        "u.x.title = 'إلغاء';" to "u.x.title = 'Cancel';",
        "'الملف كبير جداً'" to "'File is too large'",
        "'لم يعد الإرسال مسموحاً'" to "'Sending is no longer allowed'",
        "'تعذّر الإرسال'" to "'Couldn’t send'",
        "u.reason = 'انقطع الاتصال';" to "u.reason = 'Connection lost';",
        "'هل أنت متأكد من إلغاء هذا الملف؟'" to "'Are you sure you want to cancel this file?'",
        "' · في الانتظار'" to "' · queued'",
        "' · ✓ تم الإرسال'" to "' · ✓ Sent'",
        "' · أُلغي'" to "' · Cancelled'",
        "busy ? 'جارٍ النقل' : (bad ? 'انتهى وبعض الملفات لم تكتمل' : 'اكتمل النقل ✓')" to "busy ? 'Transferring' : (bad ? 'Finished, some files are incomplete' : 'Transfer complete ✓')",
        "finished + ' من ' + items + ' ملف'" to "finished + ' of ' + items + ' files'",
        "'/ث' + LRM + ' · المتبقي '" to "'/s' + LRM + ' · remaining '"
    )
}
