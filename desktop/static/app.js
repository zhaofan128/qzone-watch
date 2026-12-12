/* QzoneWatch · 桌面网页版前端

   v2 变化：
   - 账号池：多个 QQ 号各自独立，可增删改测
   - 对象绑定：每个监控对象可指定用哪个账号读
   - 评论内联：说说的评论直接在卡片里展开，支持楼中楼和分页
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

/* ---------------- 基础工具 ---------------- */
function el(tag, cls, text) {
  var n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

/* 图片懒加载：列表可能有 200 条动态、上百张缩略图，
   只给即将进入视口的图设置 src，避免一次性解码拖慢滚动。 */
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

/** 卡片被移除/重建时解除图片观察，避免观察器一直持有已脱离文档的节点 */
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
  if (d.toDateString() === now.toDateString())
    return "今天 " + pad(d.getHours()) + ":" + pad(d.getMinutes());
  var yst = new Date(now.getTime() - 86400000);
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
  if (diff < 0) return "刚刚";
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

function toast(msg, kind) {
  var t = el("div", "toast " + (kind || ""), msg);
  $("toasts").appendChild(t);
  setTimeout(function () {
    t.style.opacity = "0";
    t.style.transition = "opacity .25s";
    setTimeout(function () { t.remove(); }, 260);
  }, 3600);
}

function api(path, method, body) {
  var opt = { method: method || "GET", headers: {} };
  if (body !== undefined) {
    opt.headers["Content-Type"] = "application/json";
    opt.body = JSON.stringify(body);
  }
  return fetch(path, opt).then(function (r) {
    return r.json().catch(function () { return { ok: false, error: "返回不是 JSON" }; });
  }).then(function (res) {
    if (res && res.ok === false && res.error) {
      var e = new Error(res.error);
      e.payload = res;
      throw e;
    }
    return res;
  });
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
  var txt = $("stateText");
  var chipMode = "";
  var chipText;
  if (!state.accounts.length) {
    chipMode = "warn";
    chipText = "未添加账号";
  } else if (cfg.paused) {
    chipText = "已暂停";
  } else if (state.meta.last_check_ok === false) {
    chipMode = "err";
    chipText = "检查失败";
  } else {
    chipMode = "live";
    chipText = "监控中";
  }
  // 每 15 秒轮询一次，状态没变就别反复写 DOM
  var chipCls = "state" + (chipMode ? " " + chipMode : "");
  if (chip.className !== chipCls) chip.className = chipCls;
  if (txt.textContent !== chipText) txt.textContent = chipText;

  var demoDisplay = data.demo ? "flex" : "none";
  if ($("demoNotice").style.display !== demoDisplay) {
    $("demoNotice").style.display = demoDisplay;
  }

  var bar = $("errBar");
  if (state.accounts.length && state.meta.last_error && state.meta.last_check_ok === false) {
    var errText = "上次检查：" + state.meta.last_error;
    if (bar.textContent !== errText) bar.textContent = errText;
    bar.classList.add("show");
  } else {
    bar.classList.remove("show");
  }

  renderAccounts(state.accounts);
  renderTargets(state.targets);
  renderAccountSelects(state.accounts);

  if (document.activeElement !== $("interval")) $("interval").value = cfg.interval_minutes || 30;
  $("fallbackToggle").checked = cfg.auto_fallback !== false;
  $("notifyToggle").checked = cfg.notify_browser !== false;
  $("pauseToggle").checked = !!cfg.paused;
  if (document.activeElement !== $("webhookInput")) {
    var wh = cfg.webhook_url || "";
    if ($("webhookInput").value !== wh) $("webhookInput").value = wh;
  }
  var pc = $("pushChip");
  var pcText = cfg.webhook_set ? "已配置" : "未配置";
  var pcCls = "chip" + (cfg.webhook_set ? " on" : " warn");
  if (pc.textContent !== pcText) pc.textContent = pcText;
  if (pc.className !== pcCls) pc.className = pcCls;

  renderLogs(state.logs);
  paintNextCheck();
}

/* ---------------- 账号列表 ---------------- */
var lastAccountsSig = "\u0000";

function renderAccounts(list) {
  var box = $("accountList");
  $("accountChip").textContent = list.length + " 个";

  // 每 15 秒轮询一次，内容没变就别重建 DOM，避免滚动时强制布局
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
    box.appendChild(el("div", "target-empty", "还没有账号。下面粘贴一个 Cookie 加进来。"));
    return;
  }

  list.forEach(function (a) {
    var row = el("div", "account-item" + (a.enabled === false ? " off" : ""));

    var main = el("div", "ai-main");
    var nameRow = el("div", "ai-name-row");
    nameRow.appendChild(el("span", "ai-name", a.label || "账号"));
    if (a.uin) nameRow.appendChild(el("span", "ai-uin", "QQ " + a.uin));
    if (a.enabled === false) nameRow.appendChild(el("span", "chip tiny", "已停用"));
    main.appendChild(nameRow);

    var bits = [];
    if (a.last_ok === true) bits.push("上次读取成功");
    else if (a.last_ok === false) bits.push("上次失败");
    else bits.push("还没用过");
    if (a.last_used_at) bits.push(fmtAgo(a.last_used_at));
    var sub = el("div", "ai-sub" + (a.last_ok === false ? " bad" : ""), bits.join(" · "));
    main.appendChild(sub);

    if (a.last_ok === false && a.last_error) {
      main.appendChild(el("div", "ai-err", a.last_error));
    }
    row.appendChild(main);

    var acts = el("div", "ai-acts");

    var test = el("button", "btn tiny", "测");
    test.title = "用这个账号试读所有对象";
    test.addEventListener("click", function () {
      test.disabled = true;
      test.textContent = "…";
      api("/api/accounts/" + a.id + "/test", "POST", {}).then(function (res) {
        var okN = (res.results || []).filter(function (r) { return r.ok; }).length;
        toast(okN ? "这个账号能读 " + okN + "/" + res.results.length + " 个对象" : "这个账号一个都读不到",
          okN ? "ok" : "bad");
        refresh(true);
      }).catch(function (e) { toast(e.message, "bad"); })
        .then(function () { test.disabled = false; test.textContent = "测"; });
    });
    acts.appendChild(test);

    var toggle = el("button", "btn tiny", a.enabled === false ? "启用" : "停用");
    toggle.addEventListener("click", function () {
      api("/api/accounts/" + a.id, "POST", { enabled: a.enabled === false }).then(function () {
        return refresh(true);
      }).catch(function (e) { toast(e.message, "bad"); });
    });
    acts.appendChild(toggle);

    var del = el("button", "btn tiny danger", "删");
    var armed = false, timer = null;
    del.addEventListener("click", function () {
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
      api("/api/accounts/" + a.id, "DELETE").then(function () {
        toast("已移除账号");
        return refresh(true);
      }).catch(function (e) { toast(e.message, "bad"); });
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
  $("targetChip").textContent = list.length + " 个";

  // 建签名：对象信息、绑定账号名都没变就不重建，连头像请求也不会重发
  var parts = [];
  for (var i = 0; i < list.length; i++) {
    var t0 = list[i];
    parts.push([t0.qq, t0.nickname, t0.count_new, t0.count_all, t0.account_id,
      t0.last_ok === false ? 0 : 1, t0.last_check, t0.note, t0.last_error].join(":"));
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
    if (t.last_ok === false) bits.push("读不到");
    else if (t.last_check) bits.push(fmtAgo(t.last_check));
    main.appendChild(el("div", "ti-sub" + (t.last_ok === false ? " bad" : ""), bits.join(" · ")));

    // 用哪个账号读
    var acc = t.account_id ? accMap[t.account_id] : null;
    var accLine = el("div", "ti-acc",
      acc ? ("账号：" + (acc.label || acc.uin)) : "账号：自动");
    main.appendChild(accLine);

    if (t.note) main.appendChild(el("div", "ti-note", t.note));
    if (t.last_ok === false && t.last_error) {
      main.appendChild(el("div", "ti-err", t.last_error));
    }
    row.appendChild(main);

    var acts = el("div", "ti-acts");

    // 探测：这个对象到底能不能读
    var probe = el("button", "btn tiny", "探测");
    probe.title = "逐个模块检查能读到什么";
    probe.addEventListener("click", function (e) {
      if (e && e.stopPropagation) e.stopPropagation();
      probe.disabled = true;
      probe.textContent = "…";
      api("/api/targets/" + t.qq + "/probe", "POST", {}).then(function (res) {
        showProbe(t, res);
        return refresh(true);
      }).catch(function (e) { toast(e.message, "bad"); })
        .then(function () { probe.disabled = false; probe.textContent = "探测"; });
    });
    acts.appendChild(probe);

    var only = el("button", "btn tiny", "看TA");
    only.title = "只看这个对象的动态";
    only.addEventListener("click", function (e) {
      if (e && e.stopPropagation) e.stopPropagation();
      selectTarget(t.qq);
    });
    acts.appendChild(only);

    var del = el("button", "btn tiny danger", "移除");
    var armed = false, timer = null;
    del.addEventListener("click", function (e) {
      if (e && e.stopPropagation) e.stopPropagation();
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
      api("/api/targets/" + t.qq, "DELETE").then(function () {
        toast("已移除 " + t.qq);
        return refresh(true, true);
      }).catch(function (e) { toast(e.message, "bad"); });
    });
    acts.appendChild(del);

    row.appendChild(acts);
    box.appendChild(row);
  });

  paintTargetActive();
}

var lastSelectsSig = "\u0000";

function renderAccountSelects(list) {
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
  var keep = sel.value;
  sel.innerHTML = "";
  sel.appendChild(new Option("自动挑一个能读到的", ""));
  list.forEach(function (a) {
    sel.appendChild(new Option((a.label || "账号") + (a.uin ? "（" + a.uin + "）" : ""), a.id));
  });
  sel.value = keep;

  var f = $("filterTarget");
  var keepF = state.filter || "";
  f.innerHTML = "";
  f.appendChild(new Option("全部对象", ""));
  state.targets.forEach(function (t) {
    f.appendChild(new Option(t.nickname || ("QQ " + t.qq), t.qq));
  });
  f.value = keepF;
  if (f.value !== keepF) {
    state.filter = "";
    f.value = "";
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
    var dot = el("i", "probe-dot " + (ok ? "ok" : "no"));
    row.appendChild(dot);
    row.appendChild(el("span", "probe-label", label));
    row.appendChild(el("span", "probe-val" + (ok ? " ok" : " no"), ok ? "可读" : "读不到"));
    if (extra) row.appendChild(el("span", "probe-extra", extra));
    body.appendChild(row);
  }

  line("说说 / 动态", r.moods, r.strategy || "");
  line("相册", r.album, r.album_note || "");
  line("留言板", r.board, r.board_note || "");
  line("个人档", r.profile, r.profile_note || "");

  if (r.nickname) {
    body.appendChild(el("div", "probe-note", "昵称：" + r.nickname));
  }

  if (res.readable) {
    body.appendChild(el("div", "probe-note ok", "这个对象能读，已经可以直接监控。"));
  } else {
    var hint = el("div", "probe-note bad", r.hint || "读不到");
    body.appendChild(hint);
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
    var d = parseDate(l.at);
    li.appendChild(el("time", null, d
      ? pad(d.getMonth() + 1) + "-" + pad(d.getDate()) + " " + pad(d.getHours()) + ":" + pad(d.getMinutes())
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
  var av = el("img", "post-avatar");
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
  var pos = 0;

  function paintComments(list, append) {
    if (!append) cmtBox.innerHTML = "";
    list.forEach(function (c) {
      var line = el("div", "comment" + (c.depth ? " reply" : ""));
      if (c.depth) {
        var arrow = el("span", "cmt-arrow", "↳");
        line.appendChild(arrow);
      }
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
    if (!append) {
      btn.textContent = "正在拉取评论…";
    }
    api("/api/comments", "POST", {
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
    var open = el("a", null, "在网页里看");
    open.href = "javascript:void(0)";
    open.style.marginLeft = "10px";
    open.addEventListener("click", function (e) {
      e.preventDefault();
      window.open(p.url, "_blank");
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
  var openLink = el("a", null, "打开原动态 ↗");
  openLink.href = p.url;
  openLink.target = "_blank";
  openLink.rel = "noreferrer";
  foot.appendChild(openLink);
  card.appendChild(foot);

  return card;
}

/* 增量渲染：按 id 复用卡片，只插拔真正变化的节点。
   以前每次刷新都清空重建，图片全部重新解码，滚动时必然掉帧。 */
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
      box.appendChild(el("p", null, "点右上角「立即检查」读一次。第一次会把已有的说说读进来做基线，之后新增的才会提醒你。"));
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

function paintNextCheck() {
  var sub = $("feedSub");
  if (!sub) return;
  var posts = state.posts || [];
  var newCount = posts.filter(function (p) { return p.is_new; }).length;
  var targets = state.targets.length;

  var left = state.nextCheckIn;
  if (left != null && state.statusAt) {
    left = left - Math.floor((Date.now() - state.statusAt) / 1000);
  }

  var head;
  var scope = state.filter ? ("只看 " + findTargetName(state.filter) + " · ") : "";
  if (!posts.length) head = scope + "还没有抓到动态";
  else head = scope + "共 " + posts.length + " 条" + (newCount ? " · " + newCount + " 条未读" : " · 全部已读");
  if (!state.filter && targets) head += " · " + targets + " 个对象";
  var text = head + " · " + fmtLeft(left);
  if (sub.textContent !== text) sub.textContent = text;
}

setInterval(function () {
  if (document.hidden) return;
  paintNextCheck();
}, 1000);

function openLightbox(src) {
  $("lightboxImg").src = src;
  $("lightbox").classList.add("show");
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
  var params = [];
  if (qq) params.push("qq=" + encodeURIComponent(qq));
  // 数据版本没变时服务端只回 {changed:false}，不再传整包动态
  if (!force && lastPostsRev !== null && lastPostsRevFilter === qq) {
    params.push("rev=" + encodeURIComponent(lastPostsRev));
  }
  var q = params.length ? "?" + params.join("&") : "";
  return api("/api/posts" + q).then(function (ps) {
    if (ps && ps.rev != null) {
      lastPostsRev = ps.rev;
      lastPostsRevFilter = qq;
    }
    if (ps && ps.changed === false) return;
    renderPosts((ps && ps.posts) || []);
  });
}

var checking = false;

function doCheck(silent) {
  if (checking) return Promise.resolve();
  checking = true;
  var btn = $("checkBtn");
  if (!silent) {
    btn.disabled = true;
    $("progress").style.display = "block";
  }
  return api("/api/check", "POST", {}).then(function (res) {
    if (!silent) {
      var okN = (res.targets || []).filter(function (t) { return t.ok; }).length;
      if (res.new_count) toast("发现 " + res.new_count + " 条新动态", "ok");
      else if (res.ok) toast("检查完了，没有新动态");
      else toast("检查失败：" + (res.error || ""), "bad");
    }
    return refresh(true, true);
  }).catch(function (e) {
    if (!silent) toast(e.message, "bad");
  }).then(function () {
    checking = false;
    if (!silent) {
      btn.disabled = false;
      $("progress").style.display = "none";
    }
  });
}

function addAccount() {
  var cookie = $("cookieInput").value.trim();
  var label = $("accountLabel").value.trim();
  if (!cookie) { toast("先粘贴 Cookie", "bad"); return; }
  var btn = $("saveCookieBtn");
  btn.disabled = true;
  api("/api/accounts", "POST", { cookie: cookie, label: label }).then(function (res) {
    $("cookieInput").value = "";
    $("accountLabel").value = "";
    toast("已添加账号「" + res.account.label + "」", "ok");
    return refresh(true);
  }).catch(function (e) {
    toast(e.message, "bad");
  }).then(function () { btn.disabled = false; });
}

function addTarget() {
  var qq = $("targetQQ").value.trim();
  if (!/^\d{5,12}$/.test(qq)) { toast("QQ 号只能是 5-12 位数字", "bad"); return; }
  var btn = $("addTargetBtn");
  btn.disabled = true;
  api("/api/targets", "POST", {
    qq: qq,
    account_id: $("targetAccount").value || "",
    note: $("targetNote").value.trim()
  }).then(function () {
    $("targetQQ").value = "";
    $("targetNote").value = "";
    toast("已添加，正在读 TA 的动态", "ok");
    return refresh(true, true).then(function () { return doCheck(true); });
  }).catch(function (e) {
    toast(e.message, "bad");
  }).then(function () { btn.disabled = false; });
}

function saveSettings() {
  var v = parseInt($("interval").value, 10) || 30;
  if (v < 5) v = 5;
  api("/api/config", "POST", {
    interval_minutes: v,
    auto_fallback: $("fallbackToggle").checked,
    notify_browser: $("notifyToggle").checked,
    paused: $("pauseToggle").checked
  }).then(function () {
    toast("设置已保存", "ok");
    return refresh(true);
  }).catch(function (e) { toast(e.message, "bad"); });
}

function savePush() {
  var url = $("webhookInput").value.trim();
  api("/api/config", "POST", { webhook_url: url }).then(function () {
    toast(url ? "推送地址已保存" : "已清空推送地址", "ok");
    return refresh(true);
  }).catch(function (e) { toast(e.message, "bad"); });
}

function exportMarkdown() {
  if (!state.posts.length) { toast("还没有内容可以导出", "bad"); return; }
  var md = "# 空间动态导出\n\n";
  state.posts.forEach(function (p) {
    md += "## " + (p.target_nickname || p.target_qq) + " · " + fmtTime(p.created_at) + "\n\n";
    md += (p.text || "") + "\n\n";
    if (p.images && p.images.length) {
      p.images.forEach(function (im) { md += "![](" + im.url + ")\n"; });
      md += "\n";
    }
    (p.comments || []).forEach(function (c) {
      md += (c.depth ? "  - " : "- ") + c.name + "：" + c.text + "\n";
    });
    md += "\n[" + "原动态" + "](" + p.url + ")\n\n---\n\n";
  });
  var blob = new Blob([md], { type: "text/markdown;charset=utf-8" });
  var a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = "qzone-export.md";
  a.click();
  setTimeout(function () { URL.revokeObjectURL(a.href); }, 3000);
}

/* ---------------- 绑定 ---------------- */
function bind() {
  $("saveCookieBtn").addEventListener("click", addAccount);
  $("addTargetBtn").addEventListener("click", addTarget);
  $("saveIntervalBtn").addEventListener("click", saveSettings);
  $("savePushBtn").addEventListener("click", savePush);
  $("checkBtn").addEventListener("click", function () { doCheck(false); });
  $("readBtn").addEventListener("click", function () {
    api("/api/posts/read", "POST", { qq: state.filter }).then(function () {
      toast("已标为已读");
      return refresh(true, true);
    }).catch(function (e) { toast(e.message, "bad"); });
  });
  $("exportBtn").addEventListener("click", exportMarkdown);
  $("refreshLogsBtn").addEventListener("click", function () {
    refresh(true).then(function () { toast("已刷新"); });
  });
  $("testPushBtn").addEventListener("click", function () {
    api("/api/push-test", "POST", {}).then(function (res) {
      toast("推送成功（" + res.channel + "）", "ok");
    }).catch(function (e) { toast(e.message, "bad"); });
  });

  $("filterTarget").addEventListener("change", function (e) {
    selectTarget(e.target.value);
  });

  $("prevPage").addEventListener("click", function () { goPage(-1); });
  $("nextPage").addEventListener("click", function () { goPage(1); });

  $("targetQQ").addEventListener("keydown", function (e) {
    if (e.key === "Enter") { e.preventDefault(); addTarget(); }
  });

  $("cookieHelpBtn").addEventListener("click", function () {
    $("cookieModal").classList.add("show");
  });
  $("closeModal").addEventListener("click", function () {
    $("cookieModal").classList.remove("show");
  });
  $("closeProbe").addEventListener("click", function () {
    $("probeModal").classList.remove("show");
  });

  $("lightbox").addEventListener("click", function () {
    $("lightbox").classList.remove("show");
  });

  // 开关即时生效，不用再点保存
  ["fallbackToggle", "notifyToggle", "pauseToggle"].forEach(function (id) {
    $(id).addEventListener("change", function () {
      api("/api/config", "POST", {
        auto_fallback: $("fallbackToggle").checked,
        notify_browser: $("notifyToggle").checked,
        paused: $("pauseToggle").checked
      }).then(function () { return refresh(true); })
        .catch(function (e) { toast(e.message, "bad"); });
    });
  });
}

/* ---------------- 启动 ---------------- */
function boot() {
  bind();
  refresh(true, true);
  setInterval(function () {
    if (!document.hidden) refresh(true);
  }, 15000);
}

boot();
