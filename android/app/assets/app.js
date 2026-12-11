/* 空间盯梢 · Android 前端
   所有请求通过 Native bridge 交给 Java 层，页面本身不发网络请求。 */

var $ = function (id) { return document.getElementById(id); };

var state = { config: null, meta: null, posts: [], logs: [] };
var seq = 0;
var pending = {};
var isAndroid = !!(window.Native && window.Native.platform);

/* ---------------- bridge ---------------- */
window.__native = function (id, json) {
  var p = pending[id];
  if (!p) return;
  delete pending[id];
  var data = {};
  try { data = JSON.parse(json); } catch (e) { data = { ok: false, error: "返回解析失败" }; }
  p(data);
};

function call(path, body) {
  return new Promise(function (resolve) {
    if (!isAndroid) { resolve({ ok: false, error: "需要在 App 内使用" }); return; }
    var id = "c" + (++seq);
    pending[id] = resolve;
    try {
      Native.post(path, JSON.stringify(body || {}), id);
    } catch (e) {
      delete pending[id];
      resolve({ ok: false, error: String(e) });
    }
  });
}

function syncState() {
  try { return JSON.parse(Native.state()); } catch (e) { return null; }
}
function syncPosts() {
  try { return JSON.parse(Native.posts()); } catch (e) { return null; }
}

function api(path, body) {
  if (isAndroid) {
    return call(path, body).then(function (res) {
      if (res && res.ok === false && res.error) throw new Error(res.error);
      return res;
    });
  }
  var isGet = path === "/api/status" || path === "/api/posts";
  return fetch(path, isGet ? {} : {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body || {})
  }).then(function (r) { return r.json(); }).then(function (res) {
    if (res && res.ok === false && res.error) throw new Error(res.error);
    return res;
  });
}

/* ---------------- 工具 ---------------- */
function toast(msg, kind) {
  var el = document.createElement("div");
  el.className = "toast " + (kind || "");
  el.textContent = msg;
  $("toasts").appendChild(el);
  setTimeout(function () {
    el.style.opacity = "0";
    el.style.transition = "opacity .25s";
    setTimeout(function () { el.remove(); }, 260);
  }, 3400);
}

function pad(n) {
  var s = String(n);
  return s.length < 2 ? "0" + s : s;
}

function parseDate(s) {
  if (!s) return null;
  var d = new Date(s);
  return isNaN(d.getTime()) ? null : d;
}

function fmtTime(s) {
  var d = parseDate(s);
  if (!d) return "—";
  var now = new Date();
  var sameDay = d.toDateString() === now.toDateString();
  var yst = new Date(now.getTime() - 86400000);
  if (sameDay) return "今天 " + pad(d.getHours()) + ":" + pad(d.getMinutes());
  if (d.toDateString() === yst.toDateString())
    return "昨天 " + pad(d.getHours()) + ":" + pad(d.getMinutes());
  if (d.getFullYear() === now.getFullYear())
    return (d.getMonth() + 1) + "月" + d.getDate() + "日 " + pad(d.getHours()) + ":" + pad(d.getMinutes());
  return d.getFullYear() + "-" + pad(d.getMonth() + 1) + "-" + pad(d.getDate());
}

function fmtAgo(s) {
  var d = parseDate(s);
  if (!d) return "";
  var diff = Math.floor((Date.now() - d.getTime()) / 1000);
  if (diff < 60) return "刚刚";
  if (diff < 3600) return Math.floor(diff / 60) + " 分钟前";
  if (diff < 86400) return Math.floor(diff / 3600) + " 小时前";
  return Math.floor(diff / 86400) + " 天前";
}

function fmtLeft(sec) {
  if (sec == null || sec < 0) return "—";
  if (sec <= 0) return "马上检查";
  if (sec < 60) return sec + " 秒后";
  var m = Math.floor(sec / 60);
  if (m < 60) return m + " 分钟后";
  return Math.floor(m / 60) + " 小时 " + (m % 60) + " 分后";
}

function el(tag, cls, text) {
  var n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

/* ---------------- 渲染 ---------------- */
function applyStatus(data) {
  state.config = data.config || {};
  state.meta = data.meta || {};
  state.logs = data.logs || [];
  state.nextCheckIn = data.next_check_in;

  var cfg = state.config;
  var chip = $("stateChip");
  var txt = $("stateChipText");
  chip.className = "state";

  if (!cfg.cookie_set) {
    chip.classList.add("warn");
    txt.textContent = "未登录";
    $("stateText").textContent = "未连接";
  } else if (cfg.paused) {
    txt.textContent = "已暂停";
    $("stateText").textContent = "已暂停";
  } else if (state.meta.last_check_ok === false) {
    chip.classList.add("err");
    txt.textContent = "检查失败";
    $("stateText").textContent = "检查失败";
  } else {
    chip.classList.add("live");
    txt.textContent = "监控中";
    $("stateText").textContent = "监控中";
  }

  // 未登录 → 引导页
  $("hero").classList.toggle("hide", !!cfg.cookie_set);
  $("mainGrid").classList.toggle("hide", !cfg.cookie_set);

  // 错误条
  var bar = $("errBar");
  if (cfg.cookie_set && state.meta.last_error && state.meta.last_check_ok === false) {
    bar.textContent = "上次检查失败：" + state.meta.last_error;
    bar.classList.add("show");
  } else {
    bar.classList.remove("show");
  }

  // 目标
  var qq = cfg.target_qq || "—";
  $("targetName").textContent = cfg.nickname || qq;
  $("targetChip").textContent = cfg.nickname ? qq : "QQ";
  $("targetQQ").value = qq;
  $("interval").value = cfg.interval_minutes || 30;

  var av = $("avatar");
  av.src = "https://q1.qlogo.cn/g?b=sdk&s=100&nk=" + qq;
  av.onerror = function () { av.style.visibility = "hidden"; };

  if (!cfg.cookie_set) {
    $("targetSub").textContent = "未登录";
  } else {
    var last = state.meta.last_check ? "上次 " + fmtAgo(state.meta.last_check) : "还没有检查过";
    var left = fmtLeft(state.nextCheckIn);
    $("targetSub").textContent = last + " · " + left;
  }

  // 登录状态
  var cc = $("cookieChip");
  if (cfg.cookie_set) {
    cc.textContent = "已登录";
    cc.className = "chip on";
    $("cookieHint").textContent = "登录信息已保存在本机。过期后重新登录一次即可。";
  } else {
    cc.textContent = "未登录";
    cc.className = "chip warn";
    $("cookieHint").textContent = "还没有登录，上面点「登录 QQ 空间」即可。";
  }

  $("notifyToggle").checked = cfg.notify_browser !== false;
  var warn = $("notifyWarn");
  if (warn) {
    var granted = cfg.notify_granted !== false;
    warn.style.display = (cfg.notify_browser !== false && !granted && cfg.cookie_set) ? "flex" : "none";
  }
  $("pauseToggle").checked = !!cfg.paused;
  $("insecureToggle").checked = !!cfg.insecure;
  $("notifyChip").textContent = cfg.notify_browser !== false ? "开" : "关";
  $("notifyChip").className = "chip" + (cfg.notify_browser !== false ? " on" : "");

  renderLogs(state.logs);
}

function renderLogs(logs) {
  var ul = $("logs");
  ul.innerHTML = "";
  if (!logs || !logs.length) {
    var li = el("li");
    li.innerHTML = "<time>--:--</time><span>暂无记录</span>";
    ul.appendChild(li);
    return;
  }
  logs.forEach(function (l) {
    var li = el("li");
    var t = parseDate(l.at);
    var time = el("time", null, t ? pad(t.getMonth() + 1) + "-" + pad(t.getDate()) + " " + pad(t.getHours()) + ":" + pad(t.getMinutes()) : "--");
    var span = el("span", null, l.message + (l.count > 1 ? " ×" + l.count : ""));
    if (!l.ok) span.className = "bad";
    li.appendChild(time);
    li.appendChild(span);
    ul.appendChild(li);
  });
}

function buildPost(p) {
  var cfg = state.config || {};
  var card = el("article", "post" + (p.is_new ? " is-new" : ""));

  var top = el("div", "post-top");
  var av = document.createElement("img");
  av.className = "post-avatar";
  av.src = "https://q1.qlogo.cn/g?b=sdk&s=100&nk=" + (cfg.target_qq || "");
  av.onerror = function () { av.remove(); };
  top.appendChild(av);
  top.appendChild(el("span", "post-who", cfg.nickname || "QQ " + (cfg.target_qq || "")));
  if (p.is_new) top.appendChild(el("span", "badge-new", "NEW"));
  top.appendChild(el("span", "post-time", fmtTime(p.created_at)));
  card.appendChild(top);

  if (p.text) card.appendChild(el("div", "post-text", p.text));

  if (p.images && p.images.length) {
    var grid = el("div", "pics" + (p.images.length === 1 ? " single" : ""));
    p.images.forEach(function (im) {
      var box = el("div", "pic");
      var img = document.createElement("img");
      img.src = im.url;
      img.loading = "lazy";
      img.onerror = function () { box.remove(); };
      box.appendChild(img);
      if (im.is_video) {
        var play = el("div", "play");
        play.innerHTML = '<svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor"><path d="M8 5v14l11-7z"/></svg>';
        box.appendChild(play);
      }
      box.addEventListener("click", function () { openLightbox(im.url); });
      grid.appendChild(box);
    });
    card.appendChild(grid);
  }

  if (p.repost && p.repost.text) {
    var rp = el("div", "repost");
    if (p.repost.name) rp.appendChild(el("div", "who", p.repost.name));
    rp.appendChild(el("div", null, p.repost.text));
    card.appendChild(rp);
  }

  if (p.comments && p.comments.length) {
    var btn = el("button", "cmt-toggle", "查看 " + p.comments.length + " 条评论");
    var box2 = el("div", "comments");
    p.comments.forEach(function (c) {
      var line = el("div", "comment");
      line.appendChild(el("b", null, c.name + "："));
      line.appendChild(document.createTextNode(c.text));
      box2.appendChild(line);
    });
    btn.addEventListener("click", function () {
      box2.classList.toggle("open");
      btn.textContent = box2.classList.contains("open") ? "收起评论" : "查看 " + p.comments.length + " 条评论";
    });
    card.appendChild(btn);
    card.appendChild(box2);
  }

  var foot = el("div", "post-foot");
  if (p.like_count) foot.appendChild(el("span", "foot-stat", "赞 " + p.like_count));
  if (p.forward_count) foot.appendChild(el("span", "foot-stat", "转发 " + p.forward_count));
  var open = el("a", null, "打开原动态 ↗");
  open.href = "javascript:void(0)";
  open.addEventListener("click", function () {
    if (isAndroid) Native.openUrl(p.url);
    else window.open(p.url, "_blank");
  });
  foot.appendChild(open);
  card.appendChild(foot);
  return card;
}

function renderPosts(posts) {
  state.posts = posts || [];
  var list = $("postList");
  list.innerHTML = "";

  var newCount = state.posts.filter(function (p) { return p.is_new; }).length;
  $("footStat").textContent = state.posts.length ? "已存 " + state.posts.length + " 条" : "";
  $("feedSub").textContent = state.posts.length
    ? "共 " + state.posts.length + " 条" + (newCount ? " · " + newCount + " 条未读" : " · 全部已读")
    : "还没有抓到动态";

  if (!state.posts.length) {
    var box = el("div", "empty");
    var icon = el("div", "icon");
    icon.innerHTML = '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"><path d="M4 5h16v14H4z"/><path d="M4 9h16M8 13h8M8 16h5"/></svg>';
    box.appendChild(icon);
    box.appendChild(el("h3", null, "还没有内容"));
    box.appendChild(el("p", null, "点上面的「立即检查」读一次。第一次会把已有的说说读进来做基线，之后新增的才会提醒你。"));
    list.appendChild(box);
    return;
  }

  state.posts.forEach(function (p) { list.appendChild(buildPost(p)); });
}

function openLightbox(src) {
  $("lightboxImg").src = src;
  $("lightbox").classList.add("show");
}

/* ---------------- 动作 ---------------- */
var lastPostsSig = "";

function refresh(silent, force) {
  return api("/api/status").then(function (st) {
    applyStatus(st);
    return api("/api/posts");
  }).then(function (ps) {
    var list = ps.posts || [];
    var parts = [];
    for (var i = 0; i < list.length; i++) parts.push(list[i].id + ":" + (list[i].is_new ? 1 : 0));
    var sig = parts.join("|");
    // 内容没变就不重绘，避免自动轮询时列表闪烁、打断滚动
    if (force || sig !== lastPostsSig) {
      lastPostsSig = sig;
      renderPosts(list);
    }
  }).catch(function (e) {
    if (!silent) toast(e.message, "bad");
  });
}

function runCheck() {
  var btn = $("checkBtn");
  if (btn.disabled) return;
  btn.disabled = true;
  $("progress").style.display = "block";

  api("/api/check").then(function (res) {
    if (res.baseline) toast("已建立基线，读到 " + res.count + " 条历史动态", "ok");
    else if (res.new_count) toast("发现 " + res.new_count + " 条新动态", "ok");
    else toast("检查完成，没有新动态");
    return refresh(true);
  }).catch(function (e) {
    toast(e.message, "bad");
    return refresh(true);
  }).then(function () {
    btn.disabled = false;
    $("progress").style.display = "none";
  });
}

function saveTarget() {
  var qq = $("targetQQ").value.trim();
  var interval = parseInt($("interval").value, 10) || 30;
  if (!/^\d{5,12}$/.test(qq)) { toast("QQ 号看起来不对", "bad"); return; }
  api("/api/config", { target_qq: qq, interval_minutes: interval }).then(function () {
    toast("已保存", "ok");
    return refresh(true);
  }).catch(function (e) { toast(e.message, "bad"); });
}

function saveCookie() {
  var raw = $("cookieInput").value.trim();
  if (!raw) { toast("先粘贴 Cookie", "bad"); return; }
  api("/api/config", { cookie: raw }).then(function () {
    toast("已保存，正在读取…", "ok");
    $("cookieInput").value = "";
    return refresh(true).then(function () { setTimeout(runCheck, 300); });
  }).catch(function (e) { toast(e.message, "bad"); });
}

function markRead() {
  api("/api/posts/read").then(function () {
    toast("已全部标为已读");
    return refresh(true);
  }).catch(function (e) { toast(e.message, "bad"); });
}

function exportShare() {
  if (!state.posts.length) { toast("还没有内容可以导出", "bad"); return; }
  var cfg = state.config || {};
  var md = "# " + (cfg.nickname || cfg.target_qq) + " 的空间动态\n\n";
  state.posts.forEach(function (p) {
    md += "## " + fmtTime(p.created_at) + "\n\n" + (p.text || "") + "\n\n";
    if (p.images && p.images.length) {
      p.images.forEach(function (im) { md += "![](" + im.url + ")\n"; });
      md += "\n";
    }
    (p.comments || []).forEach(function (c) { md += "- " + c.name + "：" + c.text + "\n"; });
    md += "\n---\n\n";
  });
  if (isAndroid) Native.share("空间动态导出", md);
}

/* ---------------- 绑定 ---------------- */
function bind() {
  $("loginBtn").addEventListener("click", function () {
    if (isAndroid) Native.openLogin();
  });
  $("reloginBtn").addEventListener("click", function () {
    if (isAndroid) Native.openLogin();
  });
  $("manualToggle").addEventListener("click", function () {
    $("manualBox").classList.toggle("open");
  });
  $("saveCookieBtn").addEventListener("click", saveCookie);
  $("saveTargetBtn").addEventListener("click", saveTarget);
  $("checkBtn").addEventListener("click", runCheck);
  $("readBtn").addEventListener("click", markRead);
  $("refreshLogsBtn").addEventListener("click", function () { refresh(true).then(function () { toast("已刷新"); }); });

  var onb = $("openNotifyBtn");
  if (onb) onb.addEventListener("click", function () {
    try { if (window.Native && Native.openNotifySettings) Native.openNotifySettings(); } catch (e) {}
  });

  $("testNotifyBtn").addEventListener("click", function () {
    api("/api/notify-test").then(function () {
      toast("已发一条测试通知，看看状态栏", "ok");
    }).catch(function (e) { toast(e.message, "bad"); });
  });

  $("notifyToggle").addEventListener("change", function (e) {
    api("/api/config", { notify_browser: e.target.checked }).then(function () {
      $("notifyChip").textContent = e.target.checked ? "开" : "关";
      $("notifyChip").className = "chip" + (e.target.checked ? " on" : "");
    });
  });

  $("insecureToggle").addEventListener("change", function (e) {
    api("/api/config", { insecure: e.target.checked }).then(function () {
      toast(e.target.checked ? "兼容模式已开，用完记得关掉" : "兼容模式已关闭");
      return refresh(true);
    }).catch(function (err) { toast(err.message, "bad"); });
  });

  $("pauseToggle").addEventListener("change", function (e) {
    api("/api/config", { paused: e.target.checked }).then(function () {
      toast(e.target.checked ? "已暂停" : "已恢复");
      return refresh(true);
    });
  });

  $("lightbox").addEventListener("click", function () {
    $("lightbox").classList.remove("show");
  });
}

function boot() {
  bind();

  var st = syncState();
  if (st) applyStatus(st);
  var ps = syncPosts();
  if (ps) renderPosts(ps.posts || []);

  refresh(true, true);
  setInterval(function () { refresh(true); }, 20000);

  // 从后台切回来时，原生层会调这个，立刻拉一次而不是干等轮询
  window.__forceRefresh = function () { return refresh(true, true); };
}

boot();
