// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/**
 * The single page a browser gets. Deliberately plain: no frameworks, no external requests,
 * ES5 only (old Android browsers), works with the strict CSP the server sends.
 * Do not use the dollar sign inside this raw string (Kotlin would read it as a template).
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
.row{display:flex;align-items:center;gap:12px;padding:10px 0;border-top:1px solid var(--line)}
.row:first-child{border-top:0}
.row.block{display:block}
.name{flex:1;min-width:0;word-break:break-word}
.meta{font-size:13px;color:var(--muted)}
.drop{border:2px dashed var(--line);border-radius:16px;padding:28px 12px;text-align:center;cursor:pointer}
.drop.over{border-color:var(--primary)}
.bar{height:8px;border-radius:4px;background:var(--line);overflow:hidden;margin-top:6px}
.bar i{display:block;height:100%;width:0;background:var(--primary);transition:width .15s}
.hidden{display:none}
.note{margin-top:22px;text-align:center}
</style>
</head>
<body>
<div class="wrap">
  <div class="top"><div class="logo">📲</div><h1>نقل سريع</h1><div class="muted">مشاركة الملفات مع هذا الجهاز</div></div>
  <div id="state" class="muted">جارٍ التحميل…</div>
  <noscript><div class="card err">يلزم تفعيل JavaScript في المتصفح لاستخدام هذه الصفحة.</div></noscript>

  <div id="dl" class="card hidden">
    <h2>ملفات جاهزة للتحميل</h2>
    <div id="files"></div>
    <p><button id="all" class="btn" type="button">تحميل الكل</button></p>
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

  function byId(id) { return document.getElementById(id); }
  function say(text, cls) { var s = byId('state'); s.textContent = text; s.className = 'muted ' + (cls || ''); }
  function fmt(n) {
    var units = ['B', 'KB', 'MB', 'GB'], i = 0;
    while (n >= 1024 && i < 3) { n /= 1024; i++; }
    return (i ? n.toFixed(1) : String(n)) + ' ' + units[i];
  }
  function call(method, url, body, done, fail, progress) {
    var x = new XMLHttpRequest();
    x.open(method, url, true);
    x.onload = function () { done(x); };
    x.onerror = function () { if (fail) fail(); };
    if (progress && x.upload) x.upload.onprogress = progress;
    x.send(body);
  }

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
  function ready(s) {
    say('تم الاتصال ✓', 'ok');
    refresh(s);
    setTimeout(function () { watch(0); }, 3000);
  }
  function refresh(s) {
    if (s.download && s.count !== seenCount) {
      seenCount = s.count;
      byId('dl').className = 'card';
      loadFiles();
    }
    if (s.upload && !upReady) { upReady = true; byId('up').className = 'card'; initUpload(); }
  }
  // The phone's owner can add files while this page is open: look for them every few seconds.
  function watch(fails) {
    call('GET', base + 'api/status?sid=' + sid, null, function (x) {
      if (x.status !== 200) { say('انتهت الجلسة، أعد تحميل الصفحة.', 'err'); return; }
      var s = JSON.parse(x.responseText);
      if (s.state === 'denied') { say('قطع صاحب الجهاز الاتصال.', 'err'); return; }
      say('تم الاتصال ✓', 'ok');
      refresh(s);
      setTimeout(function () { watch(0); }, 3000);
    }, function () {
      if (fails < 5) { setTimeout(function () { watch(fails + 1); }, 3000); }
      else { say('انقطع الاتصال بالجهاز.', 'err'); }
    });
  }

  var links = [];
  function loadFiles() {
    call('GET', base + 'api/files?sid=' + sid, null, function (x) {
      var list = JSON.parse(x.responseText).files, box = byId('files');
      box.textContent = '';
      links = [];
      for (var i = 0; i < list.length; i++) {
        var f = list[i];
        var row = document.createElement('div');
        var label = document.createElement('div');
        var meta = document.createElement('div');
        var a = document.createElement('a');
        row.className = 'row';
        label.className = 'name';
        label.textContent = f.n;
        meta.className = 'meta';
        meta.textContent = '\u200E' + fmt(f.s) + '\u200E';
        label.appendChild(meta);
        a.className = 'btn sec';
        a.textContent = 'تحميل';
        a.href = base + 'dl/' + f.i + '?sid=' + sid;
        a.setAttribute('download', f.n);
        row.appendChild(label);
        row.appendChild(a);
        box.appendChild(row);
        links.push(a);
      }
      byId('all').onclick = function () {
        for (var k = 0; k < links.length; k++) {
          (function (el, delay) { setTimeout(function () { el.click(); }, delay); })(links[k], k * 800);
        }
      };
    });
  }

  var queue = [], busy = false;
  function initUpload() {
    var drop = byId('drop'), pick = byId('pick');
    drop.onclick = function () { pick.click(); };
    pick.onchange = function () { add(pick.files); pick.value = ''; };
    drop.ondragover = function (e) { e.preventDefault(); drop.className = 'drop over'; };
    drop.ondragleave = function () { drop.className = 'drop'; };
    drop.ondrop = function (e) { e.preventDefault(); drop.className = 'drop'; add(e.dataTransfer.files); };
  }
  function add(files) {
    for (var i = 0; i < files.length; i++) {
      var f = files[i];
      var row = document.createElement('div');
      var label = document.createElement('div');
      var bar = document.createElement('div');
      var fill = document.createElement('i');
      row.className = 'row block';
      label.className = 'name';
      label.textContent = f.name + ' — \u200E' + fmt(f.size) + '\u200E';
      bar.className = 'bar';
      bar.appendChild(fill);
      row.appendChild(label);
      row.appendChild(bar);
      byId('queue').appendChild(row);
      queue.push({ file: f, fill: fill, label: label });
    }
    next();
  }
  function next() {
    if (busy || !queue.length) return;
    busy = true;
    var job = queue.shift(), f = job.file;
    call('PUT', base + 'up?sid=' + sid + '&name=' + encodeURIComponent(f.name), f, function (x) {
      busy = false;
      if (x.status === 200) { job.fill.style.width = '100%'; job.label.textContent = '✓ ' + f.name; job.label.className = 'name ok'; }
      else { job.label.textContent = '✗ ' + f.name + ' (تعذّر الإرسال)'; job.label.className = 'name err'; }
      next();
    }, function () {
      busy = false;
      job.label.textContent = '✗ ' + f.name + ' (انقطع الاتصال)';
      job.label.className = 'name err';
      next();
    }, function (e) {
      if (e.lengthComputable) job.fill.style.width = Math.round(e.loaded * 100 / e.total) + '%';
    });
  }

  join();
})();
</script>
</body>
</html>
"""
}
