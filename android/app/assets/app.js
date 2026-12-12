/* 空间盯梢 · Android 前端
   所有请求通过 Native bridge 交给 Java 层，页面本身不发网络请求。

   v2：
   - 账号池（多账号，各自独立）
   - 对象可绑定账号，留空＝自动挑能读到的
   - 评论在卡片内展开，支持楼中楼和「加载更多」分页
*/

var $ = function (id) { return document.getElementById(id); };

var state = {
  config: null,
  meta: null,
  posts: [],
  logs: [],
  accounts: [],
  targets: [],
  filter: "",
  page: 0,
  nextCheckIn: null,
  statusAt: 0
};
var PAGE_SIZE = 10;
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
    var timer = setTimeout(function () {
      // 原生层万一没回调，不能让 Promise 一直挂着，否则整个界面就停在旧数据上
      if (!pending[id]) return;
      delete pending[id];
      resolve({ ok: false, error: "请求超时，请稍后重试" });
    }, 25000);
    pending[id] = function (data) {
      clearTimeout(timer);
      resolve(data);
    };
    try {
      Native.post(path, JSON.stringify(body || {}), id);
    } catch (e) {
      clearTimeout(timer);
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
  return fetch(path, {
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
  var el2 = document.createElement("div");
  el2.className = "toast " + (kind || "");
  el2.textContent = msg;
  $("toasts").appendChild(el2);
  setTimeout(function () {
    el2.style.opacity = "0";
    el2.style.transition = "opacity .25s";
    setTimeout(function () { el2.remove(); }, 260);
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

function fmtShort(sec) {
  if (sec == null) return "";
  sec = Math.max(0, Math.floor(sec));
  if (sec < 60) return sec + " 秒前";
  if (sec < 3600) return Math.floor(sec / 60) + " 分钟前";
  return Math.floor(sec / 3600) + " 小时前";
}

function el(tag, cls, text) {
  var n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

/* ---------------- 图片懒加载 ----------------
   列表一次可能有 200 条动态、上百张缩略图。全部立刻解码会占满内存、
   在滚动时抢主线程。这里只给即将进入视口（含提前 600px）的图片设置 src。 */
var lazyObserver = null;

function lazyImg(img, src) {
  img.loading = "lazy";
  img.decoding = "async";
  if (!src) return;
  if (!("IntersectionObserver" in window)) {
    img.src = src;
    return;
  }
  if (!lazyObserver) {
    lazyObserver = new IntersectionObserver(function (entries) {
      for (var i = 0; i < entries.length; i++) {
        var entry = entries[i];
        if (!entry.isIntersecting) continue;
        var node = entry.target;
        lazyObserver.unobserve(node);
        if (node.__lazySrc) {
          node.src = node.__lazySrc;
          node.__lazySrc = "";
        }
      }
    }, { rootMargin: "600px 0px" });
  }
  img.__lazySrc = src;
  lazyObserver.observe(img);
}

/** 卡片被移除/重建时解除图片观察，避免 IntersectionObserver 一直持有已脱离文档的节点 */
function disposeCard(card) {
  if (!lazyObserver || !card || !card.querySelectorAll) return;
  var imgs = card.querySelectorAll("img");
  for (var i = 0; i < imgs.length; i++) {
    lazyObserver.unobserve(imgs[i]);
    imgs[i].__lazySrc = "";
  }
}

/** 老缓存里可能存了「回复 张三：@张三 ……」，渲染时再兜底去一次重复前缀 */
function tidyCommentText(text) {
  if (!text || text.charAt(0) !== "回") return text || "";
  return text.replace(/^回复\s+[^：:]{1,60}[：:]\s*@/, "@");
}

/* ---------------- 状态渲染 ---------------- */
function applyStatus(data) {
  state.config = data.config || {};
  state.meta = data.meta || {};
  state.logs = data.logs || [];
  state.accounts = state.config.accounts || [];
  state.targets = state.config.targets || [];
  state.nextCheckIn = data.next_check_in;
  state.statusAt = Date.now();

  var cfg = state.config;
  var chip = $("stateChip");
  var txt = $("stateChipText");

  var chipMode = "";
  var chipText;
  var brandText;
  if (!state.accounts.length) {
    chipMode = "warn";
    chipText = "未登录";
    brandText = "未连接";
  } else if (cfg.paused) {
    chipText = "已暂停";
    brandText = "已暂停";
  } else if (state.meta.last_check_ok === false) {
    chipMode = "err";
    chipText = "检查失败";
    brandText = "检查失败";
  } else {
    chipMode = "live";
    chipText = "监控中";
    brandText = "监控中";
  }

  // 状态每 10 秒推一次。类名和文案没变就别碰 DOM，
  // 写 className / textContent 都会让浏览器重新算样式。
  var chipCls = "state" + (chipMode ? " " + chipMode : "");
  if (chip.className !== chipCls) chip.className = chipCls;
  if (txt.textContent !== chipText) txt.textContent = chipText;
  var brand = $("stateText");
  if (brand.textContent !== brandText) brand.textContent = brandText;

  // 没有账号 → 引导页
  var hasAcc = state.accounts.length > 0;
  $("hero").classList.toggle("hide", hasAcc);
  $("mainGrid").classList.toggle("hide", !hasAcc);

  // 错误条
  var bar = $("errBar");
  if (hasAcc && state.meta.last_error && state.meta.last_check_ok === false) {
    bar.textContent = "上次检查：" + state.meta.last_error;
    bar.classList.add("show");
  } else {
    bar.classList.remove("show");
  }

  renderAccounts(state.accounts);
  renderTargets(state.targets);
  renderAccountSelects(state.accounts);

  var intervalEl = $("interval");
  var intervalVal = String(cfg.interval_minutes || 30);
  if (document.activeElement !== intervalEl && intervalEl.value !== intervalVal) {
    intervalEl.value = intervalVal;
  }

  $("notifyToggle").checked = cfg.notify_browser !== false;
  $("fallbackToggle").checked = cfg.auto_fallback !== false;
  $("pauseToggle").checked = !!cfg.paused;
  $("insecureToggle").checked = !!cfg.insecure;

  var warn = $("notifyWarn");
  if (warn) {
    var granted = cfg.notify_granted !== false;
    var warnDisplay = (cfg.notify_browser !== false && !granted && hasAcc) ? "flex" : "none";
    if (warn.style.display !== warnDisplay) warn.style.display = warnDisplay;
  }

  var nc = $("notifyChip");
  var ncText = cfg.notify_browser !== false ? "开" : "关";
  var ncCls = "chip" + (cfg.notify_browser !== false ? " on" : "");
  if (nc.textContent !== ncText) nc.textContent = ncText;
  if (nc.className !== ncCls) nc.className = ncCls;

  renderRuntime(data.runtime);
  renderLogs(state.logs);
}

/* ---------------- 账号列表 ---------------- */
var lastAccountsSig = "\u0000";

function renderAccounts(list) {
  var box = $("accountList");
  var chip = $("accountChip");
  if (chip) chip.textContent = list.length + " 个";
  if (!box) return;

  // 原生每 10 秒推一次状态。内容没变就别重建 DOM，
  // 否则滚动时每 10 秒都会来一次强制布局。
  var parts = [];
  for (var i = 0; i < list.length; i++) {
    var a0 = list[i];
    parts.push([a0.id, a0.label, a0.uin, a0.enabled === false ? 0 : 1,
      a0.last_ok, a0.last_used_at, a0.last_error].join(":"));
  }
  var sig = parts.join("|");
  if (sig === lastAccountsSig) return;
  lastAccountsSig = sig;

  box.innerHTML = "";

  if (!list.length) {
    box.appendChild(el("div", "target-empty", "还没有账号，上面点「登录 QQ 空间」加一个。"));
    return;
  }

  list.forEach(function (a) {
    var row = el("div", "account-item" + (a.enabled === false ? " off" : ""));

    var main = el("div", "ai-main");
    var nameRow = el("div", "ai-name-row");
    nameRow.appendChild(el("span", "ai-name", a.label || "账号"));
    if (a.uin) nameRow.appendChild(el("span", "ai-uin", "QQ " + a.uin));
    if (a.enabled === false) nameRow.appendChild(el("span", "chip tiny", "停用"));
    main.appendChild(nameRow);

    var bits = [];
    if (a.last_ok === true) bits.push("上次读取成功");
    else if (a.last_ok === false) bits.push("上次失败");
    else bits.push("还没用过");
    if (a.last_used_at) bits.push(fmtAgo(a.last_used_at));
    main.appendChild(el("div", "ai-sub" + (a.last_ok === false ? " bad" : ""), bits.join(" · ")));

    if (a.last_ok === false && a.last_error) {
      main.appendChild(el("div", "ai-err", a.last_error));
    }
    row.appendChild(main);

    var acts = el("div", "ai-acts");

    var test = el("button", "btn tiny", "测");
    test.addEventListener("click", function (e) {
      e.stopPropagation();
      test.disabled = true;
      test.textContent = "…";
      api("/api/accounts/test", { id: a.id }).then(function (res) {
        var n = res.ok_count || 0;
        var total = (res.results || []).length;
        toast(n ? "这个号能读 " + n + "/" + total + " 个对象" : "这个号一个都读不到",
          n ? "ok" : "bad");
        return refresh(true);
      }).catch(function (err) { toast(err.message, "bad"); })
        .then(function () { test.disabled = false; test.textContent = "测"; });
    });
    acts.appendChild(test);

    var toggle = el("button", "btn tiny", a.enabled === false ? "启用" : "停用");
    toggle.addEventListener("click", function (e) {
      e.stopPropagation();
      api("/api/accounts/update", { id: a.id, enabled: a.enabled === false })
        .then(function () { return refresh(true); })
        .catch(function (err) { toast(err.message, "bad"); });
    });
    acts.appendChild(toggle);

    var del = el("button", "btn tiny danger", "删");
    var armed = false, timer = null;
    del.addEventListener("click", function (e) {
      e.stopPropagation();
      // WebView 默认不弹 window.confirm，只能自己做两步确认
      if (!armed) {
        armed = true;
        del.textContent = "确认?";
        del.classList.add("armed");
        timer = setTimeout(function () {
          armed = false; del.textContent = "删"; del.classList.remove("armed");
        }, 3500);
        return;
      }
      clearTimeout(timer);
      api("/api/accounts/remove", { id: a.id }).then(function () {
        toast("已移除账号");
        return refresh(true, true);
      }).catch(function (err) { toast(err.message, "bad"); });
    });
    acts.appendChild(del);

    row.appendChild(acts);
    box.appendChild(row);
  });
}

/* ---------------- 监控对象列表 ---------------- */
var lastTargetsSig = "\u0000";

function renderTargets(list) {
  var box = $("targetList");
  var chip = $("targetChip");
  if (chip) chip.textContent = list.length + " 个";
  if (!box) return;

  // 原生每 10 秒推一次状态，没变化就别重绘，否则「确认移除」的两步确认会被打断
  var parts = [];
  for (var i = 0; i < list.length; i++) {
    var t0 = list[i];
    parts.push([t0.qq, t0.nickname, t0.count_new, t0.count_all, t0.account_id,
      t0.last_check_ok === false ? 0 : 1, t0.last_check].join(":"));
  }
  for (var j = 0; j < state.accounts.length; j++) {
    var a0 = state.accounts[j];
    parts.push("acc" + a0.id + ":" + (a0.label || "") + ":" + (a0.uin || ""));
  }
  var sig = parts.join("|");
  if (sig === lastTargetsSig) return;
  lastTargetsSig = sig;

  box.innerHTML = "";

  if (!list.length) {
    box.appendChild(el("div", "target-empty", "还没有对象，下面填个 QQ 号加进来。"));
    return;
  }

  var accMap = {};
  state.accounts.forEach(function (a) { accMap[a.id] = a; });

  list.forEach(function (t) {
    var row = el("div", "target-item" + (t.enabled === false ? " off" : "") +
      (state.filter === t.qq ? " active" : ""));
    row.setAttribute("data-qq", t.qq);
    row.addEventListener("click", function () { selectTarget(t.qq); });

    var av = el("img", "avatar");
    av.src = "https://q1.qlogo.cn/g?b=sdk&s=100&nk=" + t.qq;
    av.onerror = function () { av.style.visibility = "hidden"; };
    row.appendChild(av);

    var main = el("div", "ti-main");
    main.appendChild(el("div", "ti-name", t.nickname || ("QQ " + t.qq)));

    var bits = [t.qq];
    if (t.count_new) bits.push(t.count_new + " 条未读");
    else bits.push("共 " + (t.count_all || 0) + " 条");
    if (t.last_check_ok === false) bits.push("读不到");
    else if (t.last_check) bits.push(fmtAgo(t.last_check));

    main.appendChild(el("div", "ti-sub" + (t.last_check_ok === false ? " bad" : ""), bits.join(" · ")));

    var acc = t.account_id ? accMap[t.account_id] : null;
    main.appendChild(el("div", "ti-acc",
      acc ? ("账号：" + (acc.label || acc.uin)) : "账号：自动"));

    if (t.note) main.appendChild(el("div", "ti-note", t.note));
    if (t.last_check_ok === false && t.last_error) {
      main.appendChild(el("div", "ti-err", t.last_error));
    }
    row.appendChild(main);

    var acts = el("div", "ti-acts");

    var probe = el("button", "btn tiny", "探测");
    probe.addEventListener("click", function (e) {
      e.stopPropagation();
      probe.disabled = true;
      probe.textContent = "…";
      api("/api/targets/probe", { qq: t.qq }).then(function (res) {
        showProbe(t, res);
        return refresh(true);
      }).catch(function (err) { toast(err.message, "bad"); })
        .then(function () { probe.disabled = false; probe.textContent = "探测"; });
    });
    acts.appendChild(probe);

    var only = el("button", "btn tiny", "看TA");
    only.addEventListener("click", function (e) {
      e.stopPropagation();
      selectTarget(t.qq);
    });
    acts.appendChild(only);

    var del = el("button", "btn tiny danger", "移除");
    var armed = false, timer = null;
    del.addEventListener("click", function (e) {
      e.stopPropagation();
      if (!armed) {
        armed = true;
        del.textContent = "确认移除";
        del.classList.add("armed");
        timer = setTimeout(function () {
          armed = false; del.textContent = "移除"; del.classList.remove("armed");
        }, 4000);
        return;
      }
      clearTimeout(timer);
      api("/api/targets/remove", { qq: t.qq }).then(function () {
        toast("已移除 " + t.qq);
        lastTargetsSig = "\u0000";
        return refresh(true, true);
      }).catch(function (err) { toast(err.message, "bad"); });
    });
    acts.appendChild(del);

    row.appendChild(acts);
    box.appendChild(row);
  });

  paintTargetActive();
}

var lastSelectsSig = "\u0000";

function renderAccountSelects(list) {
  // 下拉项没变就不重建：<select> 重建会丢失当前焦点，
  // 而且在滚动过程中重排一次，手感会明显发顿。
  var parts = [];
  var i;
  for (i = 0; i < list.length; i++) {
    parts.push("a" + list[i].id + ":" + (list[i].label || "") + ":" + (list[i].uin || ""));
  }
  for (i = 0; i < state.targets.length; i++) {
    parts.push("t" + state.targets[i].qq + ":" + (state.targets[i].nickname || ""));
  }
  var sig = parts.join("|");
  if (sig === lastSelectsSig) return;
  lastSelectsSig = sig;

  var sel = $("targetAccount");
  if (sel) {
    var keep = sel.value;
    sel.innerHTML = "";
    sel.appendChild(new Option("自动挑一个能读到的", ""));
    list.forEach(function (a) {
      sel.appendChild(new Option((a.label || "账号") + (a.uin ? "（" + a.uin + "）" : ""), a.id));
    });
    sel.value = keep;
  }

  var f = $("filterTarget");
  if (f) {
    var keepF = state.filter || "";
    f.innerHTML = "";
    f.appendChild(new Option("全部", ""));
    state.targets.forEach(function (t) {
      f.appendChild(new Option(t.nickname || ("QQ " + t.qq), t.qq));
    });
    f.value = keepF;
    if (f.value !== keepF) {
      // 正在筛选的对象被删了，退回全部
      state.filter = "";
      f.value = "";
    }
  }
}

/* ---------------- 筛选与分页 ---------------- */
function findTargetName(qq) {
  for (var i = 0; i < state.targets.length; i++) {
    if (state.targets[i].qq === qq) {
      return state.targets[i].nickname || ("QQ " + qq);
    }
  }
  return qq;
}

function paintTargetActive() {
  var box = $("targetList");
  if (!box || !box.querySelectorAll) return;
  var items = box.querySelectorAll(".target-item");
  for (var i = 0; i < items.length; i++) {
    items[i].classList.toggle("active", items[i].getAttribute("data-qq") === state.filter);
  }
}

function selectTarget(qq) {
  qq = qq || "";
  state.filter = qq;
  state.page = 0;
  var f = $("filterTarget");
  if (f && f.value !== qq) f.value = qq;
  paintTargetActive();
  lastPostsRev = null;
  lastPostsRevFilter = null;
  loadPosts(true);

  var feed = document.querySelector ? document.querySelector(".feed") : null;
  if (feed && feed.scrollIntoView) {
    feed.scrollIntoView({ behavior: "smooth", block: "start" });
  }
}

function renderPager(total, pages) {
  var pager = $("pager");
  if (!pager) return;
  if (!total) {
    if (pager.style.display !== "none") pager.style.display = "none";
    return;
  }
  if (pager.style.display !== "flex") pager.style.display = "flex";
  var info = $("pagerInfo");
  var txt = "第 " + (state.page + 1) + " / " + pages + " 页 · 共 " + total + " 条";
  if (info && info.textContent !== txt) info.textContent = txt;
  var prev = $("prevPage");
  var next = $("nextPage");
  if (prev) prev.disabled = state.page <= 0;
  if (next) next.disabled = state.page >= pages - 1;
}

function goPage(delta) {
  var pages = Math.max(1, Math.ceil(state.posts.length / PAGE_SIZE));
  var next = Math.min(pages - 1, Math.max(0, state.page + delta));
  if (next === state.page) return;
  state.page = next;
  renderPosts(state.posts);

  var feed = document.querySelector ? document.querySelector(".feed") : null;
  if (feed && feed.scrollIntoView) {
    feed.scrollIntoView({ behavior: "smooth", block: "start" });
  }
}

/* ---------------- 探测结果 ---------------- */
function showProbe(target, res) {
  var r = res.report || {};
  $("probeTitle").textContent = "权限探测 · " + (target.nickname || target.qq);
  $("probeSub").textContent = r.account_label
    ? "用账号「" + r.account_label + "」探测的结果"
    : "探测结果";

  var body = $("probeBody");
  body.innerHTML = "";

  function line(label, ok, extra) {
    var row = el("div", "probe-row");
    row.appendChild(el("i", "probe-dot " + (ok ? "ok" : "no")));
    row.appendChild(el("span", "probe-label", label));
    row.appendChild(el("span", "probe-val" + (ok ? " ok" : " no"), ok ? "可读" : "读不到"));
    if (extra) row.appendChild(el("span", "probe-extra", extra));
    body.appendChild(row);
  }

  line("说说 / 动态", r.moods, r.strategy || "");
  line("相册", r.album, r.album_note || "");
  line("留言板", r.board, r.board_note || "");
  line("个人档", r.profile, r.profile_note || "");

  if (r.nickname) body.appendChild(el("div", "probe-note", "昵称：" + r.nickname));

  if (res.readable) {
    body.appendChild(el("div", "probe-note ok", "这个对象能读，可以直接监控。"));
  } else {
    body.appendChild(el("div", "probe-note bad", r.hint || "读不到"));
    if ((res.attempts || []).length > 1) {
      var tried = el("div", "probe-note");
      tried.textContent = "试过的账号：" + res.attempts.map(function (a) {
        return (a.account_label || "账号") + (a.moods ? "（可读）" : "（读不到）");
      }).join("、");
      body.appendChild(tried);
    }
  }

  $("probeModal").classList.add("show");
}

/* ---------------- 运行态 ---------------- */
var runtimeSnap = { rt: null, at: 0 };

function renderRuntime(rt) {
  // 只记下「这份数字是什么时候拿到的」，显示时按本地流逝补上秒数。
  // 这样即使 WebView 的定时器被系统冻结，心跳也不会停在一个死数字上。
  runtimeSnap.rt = rt || {};
  runtimeSnap.at = Date.now();
  paintRuntime();
}

function paintRuntime() {
  var rt = runtimeSnap.rt || {};
  var cfg = state.config || {};
  var needsBg = state.accounts.length > 0 && !cfg.paused;

  var bw = $("batteryWarn");
  if (bw) {
    var warnDisplay = (needsBg && rt.battery_ok === false) ? "flex" : "none";
    if (bw.style.display !== warnDisplay) bw.style.display = warnDisplay;
  }

  var line = $("runLine");
  if (!line) return;
  if (!needsBg) {
    if (line.firstChild) line.innerHTML = "";
    line.classList.remove("show", "bad");
    return;
  }

  var parts = [];
  var beat = rt.heartbeat_ago;
  if (beat !== null && beat !== undefined && runtimeSnap.at) {
    beat = beat + Math.floor((Date.now() - runtimeSnap.at) / 1000);
  }
  var alive = rt.service_running;
  var bad = !(alive && (beat === null || beat === undefined || beat < 180));

  if (!bad) {
    parts.push("后台服务运行中");
    if (beat !== null && beat !== undefined) parts.push("心跳 " + fmtShort(beat));
  } else {
    parts.push("后台服务没在运行，只能等系统闹钟唤醒");
  }
  if (rt.power_save) parts.push("省电模式已开");
  if (rt.interval_seconds) parts.push("每 " + Math.round(rt.interval_seconds / 60) + " 分钟检查");

  var text = parts.join(" · ");
  var span = line.querySelector("span");
  if (!span) {
    line.innerHTML = "";
    line.appendChild(el("i"));
    span = el("span");
    line.appendChild(span);
  }
  if (span.textContent !== text) span.textContent = text;
  line.classList.add("show");
  line.classList.toggle("bad", bad);

  paintNextCheck();
}

/* 倒计时也按本地时间走，不然「4 分钟后」会一直停在原地 */
function paintNextCheck() {
  var cfg = state.config || {};
  if (!state.accounts.length) return;
  var left = state.nextCheckIn;
  if (left != null && state.statusAt) {
    left = left - Math.floor((Date.now() - state.statusAt) / 1000);
  }
  var sub = $("feedSub");
  if (!sub) return;

  var posts = state.posts || [];
  var newCount = posts.filter(function (p) { return p.is_new; }).length;
  var targets = state.targets.length;

  var head;
  var scope = state.filter ? ("只看 " + findTargetName(state.filter) + " · ") : "";
  if (!posts.length) head = scope + "还没有抓到动态";
  else head = scope + "共 " + posts.length + " 条" + (newCount ? " · " + newCount + " 条未读" : " · 全部已读");
  if (!state.filter && targets > 1) head += " · " + targets + " 个对象";
  var text = head + " · " + fmtLeft(left);
  // 每秒都会走一次；文字没变就别碰 DOM
  if (sub.textContent !== text) sub.textContent = text;
}

/* 计时器在页面不可见时停掉，回来再启动：后台每秒改 DOM 没有意义，
   而且 WebView 冻结/解冻时容易和滚动恢复撞在一起。 */
var uiTick = null;

function startUiTick() {
  if (uiTick) return;
  uiTick = setInterval(paintRuntime, 1000);
}

function stopUiTick() {
  if (!uiTick) return;
  clearInterval(uiTick);
  uiTick = null;
}

startUiTick();

/* ---------------- 日志 ---------------- */
var lastLogsSig = "\u0000";

function renderLogs(logs) {
  var ul = $("logs");
  var parts = [];
  for (var i = 0; i < (logs || []).length; i++) {
    var l0 = logs[i];
    parts.push([l0.at, l0.message, l0.count, l0.ok].join(":"));
  }
  var sig = parts.join("|");
  if (sig === lastLogsSig) return;
  lastLogsSig = sig;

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
    li.appendChild(el("time", null, t
      ? pad(t.getMonth() + 1) + "-" + pad(t.getDate()) + " " + pad(t.getHours()) + ":" + pad(t.getMinutes())
      : "--"));
    var span = el("span", null, l.message + (l.count > 1 ? " ×" + l.count : ""));
    if (!l.ok) span.className = "bad";
    li.appendChild(span);
    ul.appendChild(li);
  });
}

/* ---------------- 动态卡片 ---------------- */
function buildPost(p) {
  var card = el("article", "post" + (p.is_new ? " is-new" : ""));

  var ownerQq = p.target_qq || "";
  var ownerName = p.target_nickname || ("QQ " + ownerQq);

  var top = el("div", "post-top");
  var av = document.createElement("img");
  av.className = "post-avatar";
  av.decoding = "async";
  av.src = "https://q1.qlogo.cn/g?b=sdk&s=100&nk=" + ownerQq;
  av.onerror = function () { av.remove(); };
  top.appendChild(av);

  var who = el("span", "post-who", ownerName);
  if (p.target_note) who.title = p.target_note;
  top.appendChild(who);
  if (p.is_new) top.appendChild(el("span", "badge-new", "NEW"));
  top.appendChild(el("span", "post-time", fmtTime(p.created_at)));
  card.appendChild(top);

  if (p.text) card.appendChild(el("div", "post-text", p.text));

  if (p.images && p.images.length) {
    var grid = el("div", "pics" + (p.images.length === 1 ? " single" : ""));
    p.images.forEach(function (im) {
      var box = el("div", "pic");
      var img = document.createElement("img");
      lazyImg(img, im.thumb || im.url);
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

  /* ----- 评论：全部在本地展开 ----- */
  var cmtTotal = p.comment_count || (p.comments ? p.comments.length : 0);
  var cmtList = (p.comments || []).slice(0);
  var cmtBox = el("div", "comments");
  var cmtOpen = false;
  var loading = false;
  var loadedAll = !!p.comments_full;

  function paintComments(list, append) {
    if (!append) cmtBox.innerHTML = "";
    list.forEach(function (c) {
      var line = el("div", "comment" + (c.depth ? " reply" : ""));
      if (c.depth) line.appendChild(el("span", "cmt-arrow", "↳"));
      line.appendChild(el("b", null, c.name || "好友"));
      line.appendChild(document.createTextNode("：" + tidyCommentText(c.text || "")));
      if (c.at) line.appendChild(el("time", "cmt-time", fmtAgo(c.at)));
      cmtBox.appendChild(line);
    });
  }

  var btn = el("button", "cmt-toggle");
  function label() {
    if (cmtOpen) return "收起评论";
    if (!cmtList.length) return cmtTotal ? "查看 " + cmtTotal + " 条评论" : "查看评论";
    if (cmtTotal > cmtList.length) return "查看全部 " + cmtTotal + " 条评论";
    return "查看 " + cmtList.length + " 条评论";
  }

  paintComments(cmtList, false);
  btn.textContent = label();

  function moreBtn() {
    var old = cmtBox.querySelector(".cmt-more");
    if (old) old.remove();
    if (loadedAll || cmtList.length >= cmtTotal) return;
    var b = el("button", "btn tiny cmt-more", "加载更多评论");
    b.addEventListener("click", function () {
      b.disabled = true;
      b.textContent = "加载中…";
      loadComments(true);
    });
    cmtBox.appendChild(b);
  }

  function loadComments(append) {
    if (loading) return;
    loading = true;
    if (!append) btn.textContent = "正在拉取评论…";

    api("/api/comments", {
      qq: p.target_qq || "",
      tid: p.id,
      pos: append ? cmtList.length : 0,
      num: 50
    }).then(function (res) {
      loading = false;
      var list = res.comments || [];
      if (list.length) {
        if (append) {
          cmtList = cmtList.concat(list);
          paintComments(list, true);
        } else {
          cmtList = list;
          paintComments(list, false);
        }
        cmtTotal = Math.max(cmtTotal, res.total || 0, cmtList.length);
        loadedAll = !res.has_more;
        cmtBox.classList.add("open");
        cmtOpen = true;
        btn.textContent = label();
        moreBtn();
      } else if (res.ok && !res.has_more) {
        // 接口明确回了「没有更多」，这才是真的没评论
        cmtBox.innerHTML = "";
        cmtBox.appendChild(el("div", "comment-empty", "这条还没有评论"));
        cmtBox.classList.add("open");
        cmtOpen = true;
        btn.textContent = "收起评论";
      } else {
        fallback("接口没给出评论内容");
      }
    }).catch(function (e) {
      loading = false;
      fallback(e.message);
    });
  }

  /** 拉不到时给原因和重试，不把用户往外推 */
  function fallback(reason) {
    cmtBox.innerHTML = "";
    var tip = el("div", "comment-empty", "没拉到评论：" + (reason || "未知原因"));
    var retry = el("a", null, "重试");
    retry.href = "javascript:void(0)";
    retry.addEventListener("click", function (e) {
      e.preventDefault();
      cmtBox.innerHTML = "";
      loadComments(false);
    });
    tip.appendChild(document.createTextNode(" "));
    tip.appendChild(retry);

    var open = el("a", null, "网页里看");
    open.href = "javascript:void(0)";
    open.style.marginLeft = "10px";
    open.addEventListener("click", function (e) {
      e.preventDefault();
      openPost(p.url);
    });
    tip.appendChild(open);

    cmtBox.appendChild(tip);
    cmtBox.classList.add("open");
    cmtOpen = true;
    btn.textContent = "收起评论";
  }

  btn.addEventListener("click", function () {
    cmtOpen = !cmtOpen;
    cmtBox.classList.toggle("open", cmtOpen);
    btn.textContent = label();
    if (!cmtOpen || loadedAll) return;
    if (cmtList.length >= cmtTotal && cmtTotal > 0) return;
    loadComments(false);
  });

  card.appendChild(btn);
  card.appendChild(cmtBox);

  var foot = el("div", "post-foot");
  if (p.like_count) foot.appendChild(el("span", "foot-stat", "赞 " + p.like_count));
  if (p.forward_count) foot.appendChild(el("span", "foot-stat", "转发 " + p.forward_count));
  var open = el("a", null, "打开原动态 ↗");
  open.href = "javascript:void(0)";
  open.addEventListener("click", function () { openPost(p.url); });
  foot.appendChild(open);
  card.appendChild(foot);
  return card;
}

/* ---------------- 动态列表：增量渲染 ----------------
   以前每次刷新都 innerHTML = "" 再重建最多 200 张卡片：
   所有图片重新创建、重新解码，滚动位置也会被强制重排。
   现在按 id 缓存卡片，内容没变就复用；只插拔真正变化的节点。 */
var cardCache = {};
var renderedEmpty = false;

function postKey(p) {
  return (p.target_qq || "") + "|" + p.id;
}

function postSig(p) {
  var comments = p.comments || [];
  var images = p.images || [];
  var repost = p.repost && p.repost.text ? (p.repost.name || "") + "\u0002" + p.repost.text : "";
  return [
    p.id, p.is_new ? 1 : 0, p.comment_count || 0, comments.length,
    p.text || "", images.length, p.target_nickname || "", p.target_note || "",
    p.created_at || "", p.like_count || 0, p.forward_count || 0, p.url || "", repost
  ].join("\u0001");
}

function renderPosts(posts) {
  state.posts = posts || [];
  var list = $("postList");
  var total = state.posts.length;
  var pages = Math.max(1, Math.ceil(total / PAGE_SIZE));
  if (state.page >= pages) state.page = pages - 1;
  if (state.page < 0) state.page = 0;
  var view = total
    ? state.posts.slice(state.page * PAGE_SIZE, (state.page + 1) * PAGE_SIZE)
    : [];

  $("footStat").textContent = total ? "已存 " + total + " 条" : "";
  paintNextCheck();

  if (!total) {
    for (var dk in cardCache) disposeCard(cardCache[dk]);
    cardCache = {};
    if (!renderedEmpty) {
      list.innerHTML = "";
      var box = el("div", "empty");
      var icon = el("div", "icon");
      icon.innerHTML = '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"><path d="M4 5h16v14H4z"/><path d="M4 9h16M8 13h8M8 16h5"/></svg>';
      box.appendChild(icon);
      box.appendChild(el("h3", null, "还没有内容"));
      box.appendChild(el("p", null, "点上面的「检查」读一次。第一次会把已有的说说读进来做基线，之后新增的才会提醒你。"));
      list.appendChild(box);
      renderedEmpty = true;
    }
    renderPager(0, 1);
    return;
  }

  if (renderedEmpty) {
    list.innerHTML = "";
    renderedEmpty = false;
  }

  // 1) 按目标顺序取卡片：能复用就复用，只有内容变了才重建
  var desired = [];
  var keep = {};
  var stale = [];
  var i, p, key, sig, card, oldCard;

  for (i = 0; i < view.length; i++) {
    p = view[i];
    key = postKey(p);
    sig = postSig(p);
    oldCard = cardCache[key];
    if (!oldCard || oldCard.__sig !== sig) {
      card = buildPost(p);
      card.__key = key;
      card.__sig = sig;
      if (oldCard && oldCard.parentNode) stale.push(oldCard);
      cardCache[key] = card;
    } else {
      card = oldCard;
    }
    desired.push(card);
    keep[key] = 1;
  }

  // 2) 被替换的旧卡片和已经消失的卡片一起摘掉
  for (i = 0; i < stale.length; i++) {
    disposeCard(stale[i]);
    if (stale[i].parentNode) stale[i].parentNode.removeChild(stale[i]);
  }
  for (key in cardCache) {
    if (keep[key]) continue;
    disposeCard(cardCache[key]);
    if (cardCache[key].parentNode) cardCache[key].parentNode.removeChild(cardCache[key]);
    delete cardCache[key];
  }

  // 3) 只移动顺序不对的节点，多数刷新（新动态插到顶部）几乎零移动
  var cur = list.firstElementChild;
  for (i = 0; i < desired.length; i++) {
    card = desired[i];
    if (card === cur) {
      cur = cur.nextElementSibling;
      continue;
    }
    list.insertBefore(card, cur || null);
  }
  while (cur) {
    var next = cur.nextElementSibling;
    list.removeChild(cur);
    cur = next;
  }

  renderPager(total, pages);
}

function openLightbox(src) {
  $("lightboxImg").src = src;
  $("lightbox").classList.add("show");
}

/* 打开原动态：优先 App 内置浏览器（自动带上登录态），否则退回系统浏览器 */
function openPost(url) {
  if (!url) return;
  try {
    if (isAndroid && Native.openInner) { Native.openInner(url); return; }
    if (isAndroid && Native.openUrl) { Native.openUrl(url); return; }
  } catch (e) { }
  window.open(url, "_blank");
}

/* ---------------- 动作 ---------------- */
var lastPostsRev = null;
var lastPostsRevFilter = null;

function refresh(silent, force) {
  return api("/api/status").then(function (st) {
    applyStatus(st);
    return loadPosts(force);
  }).catch(function (e) {
    if (!silent) toast(e.message, "bad");
  });
}

function loadPosts(force) {
  var qq = state.filter || "";
  var body = { qq: qq };
  // 带着上次的数据版本号：服务端没变化时只回 {changed:false}，
  // 不再把整包动态跨 bridge 传一遍。
  if (!force && lastPostsRev !== null && lastPostsRevFilter === qq) {
    body.rev = lastPostsRev;
  }
  return api("/api/posts", body).then(function (ps) {
    if (ps && ps.rev != null) {
      lastPostsRev = ps.rev;
      lastPostsRevFilter = qq;
    }
    if (ps && ps.changed === false) return;
    renderPosts((ps && ps.posts) || []);
  });
}

var checking = false;
var lastAutoCheckAt = 0;

/** 统一入口：silent=true 时不弹 toast、不占按钮，用于后台补检查 */
function doCheck(opts) {
  opts = opts || {};
  if (checking) return Promise.resolve(null);
  checking = true;

  var btn = $("checkBtn");
  if (!opts.silent) {
    btn.disabled = true;
    $("progress").style.display = "block";
  }

  return api("/api/check", {}).then(function (res) {
    if (!opts.silent) {
      if (res && res.baseline) toast("已建立基线，读到 " + res.count + " 条历史动态", "ok");
      else if (res && res.new_count) toast("发现 " + res.new_count + " 条新动态", "ok");
      else if (res && res.ok) toast("检查完了，没有新动态");
      else toast("检查失败：" + (res.error || ""), "bad");
    }
    return refresh(true, true).then(function () { return res; });
  }).catch(function (e) {
    if (!opts.silent) toast(e.message, "bad");
    return refresh(true);
  }).then(function () {
    checking = false;
    if (!opts.silent) {
      btn.disabled = false;
      $("progress").style.display = "none";
    }
  });
}

function runCheck() {
  return doCheck({});
}

/** 上次检查过去了多少秒 */
function lastCheckAge() {
  var d = parseDate(state.meta && state.meta.last_check);
  return d ? (Date.now() - d.getTime()) / 1000 : 1e9;
}

function addTarget() {
  var input = $("targetQQ");
  var qq = input.value.trim();
  if (!/^\d{5,12}$/.test(qq)) { toast("QQ 号只能是 5-12 位数字", "bad"); return; }
  var btn = $("addTargetBtn");
  if (btn.disabled) return;
  btn.disabled = true;

  api("/api/targets", {
    add: {
      qq: qq,
      account_id: $("targetAccount").value || "",
      note: $("targetNote").value.trim()
    }
  }).then(function () {
    input.value = "";
    $("targetNote").value = "";
    lastTargetsSig = "\u0000";
    return refresh(true, true);
  }).then(function () {
    toast("已添加，正在读 TA 的动态", "ok");
    return doCheck({ silent: true });
  }).catch(function (e) {
    toast(e.message, "bad");
  }).then(function () {
    btn.disabled = false;
  });
}

function saveInterval() {
  var v = parseInt($("interval").value, 10) || 30;
  if (v < 5) v = 5;
  api("/api/config", { interval_minutes: v }).then(function () {
    toast("间隔已保存", "ok");
    return refresh(true);
  }).catch(function (e) { toast(e.message, "bad"); });
}

function saveCookie() {
  var raw = $("cookieInput").value.trim();
  if (!raw) { toast("先粘贴 Cookie", "bad"); return; }
  api("/api/config", { cookie: raw }).then(function () {
    toast("已保存，正在读取…", "ok");
    $("cookieInput").value = "";
    lastTargetsSig = "\u0000";
    return refresh(true).then(function () { setTimeout(runCheck, 300); });
  }).catch(function (e) { toast(e.message, "bad"); });
}

function markRead() {
  api("/api/posts/read", { qq: state.filter || "" }).then(function () {
    toast("已标为已读");
    return refresh(true, true);
  }).catch(function (e) { toast(e.message, "bad"); });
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
  $("addTargetBtn").addEventListener("click", addTarget);
  $("saveIntervalBtn").addEventListener("click", saveInterval);
  $("targetQQ").addEventListener("keydown", function (e) {
    if (e.keyCode === 13) { e.preventDefault(); addTarget(); }
  });
  $("checkBtn").addEventListener("click", runCheck);
  $("readBtn").addEventListener("click", markRead);
  $("refreshLogsBtn").addEventListener("click", function () {
    refresh(true).then(function () { toast("已刷新"); });
  });

  $("filterTarget").addEventListener("change", function (e) {
    selectTarget(e.target.value);
  });

  $("prevPage").addEventListener("click", function () { goPage(-1); });
  $("nextPage").addEventListener("click", function () { goPage(1); });

  var onb = $("openNotifyBtn");
  if (onb) onb.addEventListener("click", function () {
    try { if (window.Native && Native.openNotifySettings) Native.openNotifySettings(); } catch (e) {}
  });

  var obb = $("openBatteryBtn");
  if (obb) obb.addEventListener("click", function () {
    try {
      if (window.Native && Native.openBatterySettings) Native.openBatterySettings();
      else toast("请到系统设置里允许本应用后台运行", "bad");
    } catch (e) {}
  });

  var oas = $("openAppSetBtn");
  if (oas) oas.addEventListener("click", function () {
    try {
      if (window.Native && Native.openAppSettings) Native.openAppSettings();
    } catch (e) {}
  });

  $("testNotifyBtn").addEventListener("click", function () {
    api("/api/notify-test", {}).then(function () {
      toast("已发一条测试通知，看看状态栏", "ok");
    }).catch(function (e) { toast(e.message, "bad"); });
  });

  $("notifyToggle").addEventListener("change", function (e) {
    api("/api/config", { notify_browser: e.target.checked }).then(function () {
      $("notifyChip").textContent = e.target.checked ? "开" : "关";
      $("notifyChip").className = "chip" + (e.target.checked ? " on" : "");
    }).catch(function (err) { toast(err.message, "bad"); });
  });

  $("fallbackToggle").addEventListener("change", function (e) {
    api("/api/config", { auto_fallback: e.target.checked }).then(function () {
      toast(e.target.checked ? "已开启换号重试" : "已关闭换号重试");
      return refresh(true);
    }).catch(function (err) { toast(err.message, "bad"); });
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
    }).catch(function (err) { toast(err.message, "bad"); });
  });

  $("lightbox").addEventListener("click", function () {
    $("lightbox").classList.remove("show");
  });

  var cp = $("closeProbe");
  if (cp) cp.addEventListener("click", function () {
    $("probeModal").classList.remove("show");
  });
}

function boot() {
  bind();

  var st = syncState();
  if (st) applyStatus(st);
  var ps = syncPosts();
  if (ps) {
    // 记下首页数据的版本号，紧接着的 refresh 就只需要问「变没变」，
    // 不必开机时把同一包动态解析两遍。
    if (ps.rev != null) {
      lastPostsRev = ps.rev;
      lastPostsRevFilter = state.filter || "";
    }
    renderPosts(ps.posts || []);
  }

  refresh(true);
  setInterval(function () {
    if (!document.hidden) poll();
  }, 20000);

  // 从后台切回来时，原生层会调这个，立刻联网检查而不是干等轮询
  window.__forceRefresh = function () { return refresh(true, true); };

  // 原生每 10 秒推一次状态：不依赖网页定时器，心跳和后台状态不会卡住不动
  window.__pushStatus = function (json) {
    try {
      var st2 = typeof json === "string" ? JSON.parse(json) : json;
      if (st2 && st2.ok !== false) applyStatus(st2);
    } catch (e) { }
  };
  window.__checkNow = function (force) {
    if (!state.accounts.length) return refresh(true, true);
    refresh(true);
    // 刚查过就不重复打接口，免得开关 App 也在刷请求
    if (!force && lastCheckAge() < 40) return Promise.resolve();
    return doCheck({ silent: true });
  };

  // 页面重新可见时补一次，覆盖「熄屏期间被系统冻结」的情况
  document.addEventListener("visibilitychange", function () {
    if (document.hidden) {
      stopUiTick();
    } else {
      startUiTick();
      poll();
    }
  });
}

/** 轮询：拉本地缓存；如果已经过了检查点还没查，就自己补一次 */
function poll() {
  if (document.hidden) return;
  if (!isAndroid) { refresh(true); return; }
  return refresh(true).then(function () {
    var cfg = state.config;
    if (!cfg || !state.accounts.length || cfg.paused) return;
    if (document.visibilityState === "hidden") return;
    if (state.nextCheckIn === null || state.nextCheckIn === undefined) return;
    if (state.nextCheckIn > 0) return;
    var now = Date.now();
    if (now - lastAutoCheckAt < 60000) return;
    lastAutoCheckAt = now;
    doCheck({ silent: true });
  });
}

boot();
