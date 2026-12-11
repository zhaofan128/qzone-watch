/* QzoneWatch 前端 */

const $ = (id) => document.getElementById(id);

const state = {
  config: null,
  meta: null,
  demo: true,
  knownIds: new Set(),
  firstLoad: true,
  pollTimer: null,
  checking: false,
};

/* ---------------- 工具 ---------------- */
function toast(msg, kind = "") {
  const el = document.createElement("div");
  el.className = "toast " + kind;
  el.textContent = msg;
  $("toasts").appendChild(el);
  setTimeout(() => {
    el.style.opacity = "0";
    el.style.transition = "opacity .25s";
    setTimeout(() => el.remove(), 260);
  }, 3600);
}

function pad(n) {
  return String(n).padStart(2, "0");
}

function parseDate(s) {
  if (!s) return null;
  const d = new Date(s);
  return isNaN(d.getTime()) ? null : d;
}

function fmtTime(s) {
  const d = parseDate(s);
  if (!d) return "—";
  const now = new Date();
  const sameDay = d.toDateString() === now.toDateString();
  const yst = new Date(now.getTime() - 86400000);
  const isYst = d.toDateString() === yst.toDateString();

  if (sameDay) return `今天 ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  if (isYst) return `昨天 ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  if (d.getFullYear() === now.getFullYear())
    return `${d.getMonth() + 1}月${d.getDate()}日 ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

function fmtAgo(s) {
  const d = parseDate(s);
  if (!d) return "";
  const diff = Math.floor((Date.now() - d.getTime()) / 1000);
  if (diff < 60) return "刚刚";
  if (diff < 3600) return `${Math.floor(diff / 60)} 分钟前`;
  if (diff < 86400) return `${Math.floor(diff / 3600)} 小时前`;
  return `${Math.floor(diff / 86400)} 天前`;
}

function fmtLeft(sec) {
  if (sec == null) return "—";
  if (sec <= 0) return "马上检查";
  if (sec < 60) return `${sec} 秒后检查`;
  const m = Math.floor(sec / 60);
  if (m < 60) return `${m} 分钟后检查`;
  const h = Math.floor(m / 60);
  return `${h} 小时 ${m % 60} 分后检查`;
}

/* 清理空间正文里的特殊标记 */
function cleanText(t) {
  if (!t) return "";
  return t
    .replace(/\[em\](?:e\d+|[\s\S]*?)\[\/em\]/g, "")
    .replace(/@\{uin:\d+,nick:([^,}]+)[^}]*\}/g, "@$1")
    .replace(/@\{uin:\d+,nick:([^,}]+),name:([^}]+)\}/g, "@$2")
    .trim();
}

/* ---------------- 顶部状态 ---------------- */
function renderState() {
  const cfg = state.config || {};
  const chip = $("stateChip");
  const txt = $("stateText");
  chip.className = "state";

  if (!cfg.cookie_set) {
    chip.classList.add("warn");
    txt.textContent = "待配置登录";
  } else if (cfg.paused) {
    txt.textContent = "已暂停";
  } else if (state.meta && state.meta.last_check_ok === false) {
    chip.classList.add("err");
    txt.textContent = "上次检查失败";
  } else {
    chip.classList.add("live");
    txt.textContent = "监控中";
  }

  // 失败原因直接亮在动态区顶部
  const bar = $("errBar");
  const err = (state.meta || {}).last_error;
  if (cfg.cookie_set && err && state.meta.last_check_ok === false) {
    bar.innerHTML = "";
    bar.appendChild(document.createTextNode("上次检查失败："));
    bar.appendChild(document.createTextNode(err));
    const tip = document.createElement("span");
    tip.style.color = "#a07b7a";
    tip.textContent = "  点「立即检查」可重试。";
    bar.appendChild(tip);
    bar.classList.add("show");
  } else {
    bar.classList.remove("show");
  }
}

function renderTarget() {
  const cfg = state.config || {};
  const qq = cfg.target_qq || "";
  const shown = qq || "未设置";
  $("targetName").textContent = cfg.nickname ? `${cfg.nickname}` : shown;
  $("targetName").title = qq;
  $("targetChip").textContent = qq ? (cfg.nickname ? qq : "QQ") : "—";
  $("targetQQ").value = qq;
  $("interval").value = cfg.interval_minutes || 30;

  const img = $("avatar");
  if (qq) {
    img.style.visibility = "";
    img.src = `https://q1.qlogo.cn/g?b=sdk&s=100&nk=${qq}`;
    img.onerror = () => {
      const fb = document.createElement("div");
      fb.className = "avatar-fallback";
      fb.textContent = String(qq).slice(-2);
      img.replaceWith(fb);
    };
  } else {
    img.style.visibility = "hidden";
    img.onerror = null;
  }

  const meta = state.meta || {};
  if (!cfg.cookie_set) {
    $("targetSub").textContent = "未启用，显示的是示例";
  } else {
    const left = fmtLeft(state.nextCheckIn);
    const last = meta.last_check ? `上次 ${fmtAgo(meta.last_check)}` : "还没有检查过";
    $("targetSub").textContent = `${last} · ${left}`;
  }
}

function renderChips() {
  const cfg = state.config || {};
  const c = $("cookieChip");
  if (cfg.cookie_set) {
    c.textContent = "已填写";
    c.className = "chip on";
  } else {
    c.textContent = "未配置";
    c.className = "chip warn";
  }

  const p = $("pushChip");
  if (cfg.webhook_url) {
    p.textContent = "已开启";
    p.className = "chip on";
    $("webhookInput").value = cfg.webhook_url;
  } else {
    p.textContent = "未配置";
    p.className = "chip";
  }

  $("notifyToggle").checked = !!cfg.notify_browser;
  $("pauseToggle").checked = !!cfg.paused;
  $("demoNotice").classList.toggle("show", !!state.demo);
}

function renderLogs(logs) {
  const ul = $("logs");
  ul.innerHTML = "";
  if (!logs || !logs.length) {
    const li = document.createElement("li");
    li.innerHTML = '<time>--:--</time><span>暂无记录</span>';
    ul.appendChild(li);
    return;
  }
  logs.forEach((l) => {
    const li = document.createElement("li");
    const t = parseDate(l.at);
    const time = document.createElement("time");
    time.textContent = t ? `${pad(t.getMonth() + 1)}-${pad(t.getDate())} ${pad(t.getHours())}:${pad(t.getMinutes())}` : "--";
    const span = document.createElement("span");
    span.textContent = l.message + (l.count > 1 ? ` ×${l.count}` : "");
    if (!l.ok) span.className = "bad";
    li.append(time, span);
    ul.appendChild(li);
  });
}

/* ---------------- 动态列表 ---------------- */
function el(tag, cls, text) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (text != null) n.textContent = text;
  return n;
}

function buildPost(p) {
  const card = el("article", "post" + (p.is_new ? " is-new" : ""));

  const top = el("div", "post-top");
  const av = document.createElement("img");
  av.className = "post-avatar";
  av.src = `https://q1.qlogo.cn/g?b=sdk&s=100&nk=${(state.config || {}).target_qq || ""}`;
  av.alt = "";
  av.onerror = () => av.remove();

  top.appendChild(av);
  top.appendChild(el("span", "post-who", (state.config || {}).nickname || `QQ ${(state.config || {}).target_qq || ""}`));
  if (p.is_new) top.appendChild(el("span", "badge-new", "NEW"));
  top.appendChild(el("span", "post-time", fmtTime(p.created_at)));
  card.appendChild(top);

  const text = cleanText(p.text);
  if (text) card.appendChild(el("div", "post-text", text));

  if (p.images && p.images.length) {
    const grid = el("div", "pics" + (p.images.length === 1 ? " single" : ""));
    p.images.forEach((im) => {
      const box = el("div", "pic");
      const img = document.createElement("img");
      img.src = im.url;
      img.loading = "lazy";
      img.alt = "";
      img.onerror = () => box.remove();
      box.appendChild(img);
      if (im.is_video) {
        const play = el("div", "play");
        play.innerHTML =
          '<svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor"><path d="M8 5v14l11-7z"/></svg>';
        box.appendChild(play);
      }
      box.addEventListener("click", () => openLightbox(im.url));
      grid.appendChild(box);
    });
    card.appendChild(grid);
  }

  if (p.repost) {
    const rp = el("div", "repost");
    if (p.repost.name) rp.appendChild(el("div", "who", p.repost.name));
    rp.appendChild(el("div", null, cleanText(p.repost.text)));
    card.appendChild(rp);
  }

  const cmtList = p.comments || [];
  const cmtTotal = p.comment_count || cmtList.length;
  if (cmtTotal > 0) {
    const hasBody = cmtList.length > 0;
    const btn = el("button", "cmt-toggle",
      hasBody ? `查看 ${cmtList.length} 条评论` : `查看 ${cmtTotal} 条评论（在原动态里）`);
    const box = el("div", "comments");
    cmtList.forEach((c) => {
      const line = el("div", "comment");
      const b = el("b", null, c.name + "：");
      line.appendChild(b);
      line.appendChild(document.createTextNode(cleanText(c.text)));
      box.appendChild(line);
    });
    btn.addEventListener("click", () => {
      // 列表接口没带评论内容时，直接去原动态看，别让按钮点了没反应
      if (!hasBody) {
        if (p.url) window.open(p.url, "_blank");
        return;
      }
      box.classList.toggle("open");
      btn.textContent = box.classList.contains("open")
        ? "收起评论"
        : `查看 ${cmtList.length} 条评论`;
    });
    card.appendChild(btn);
    card.appendChild(box);
  }

  const foot = el("div", "post-foot");
  if (p.like_count) foot.appendChild(el("span", "foot-stat", `赞 ${p.like_count}`));
  if (p.forward_count) foot.appendChild(el("span", "foot-stat", `转发 ${p.forward_count}`));
  if (p.source === "demo") foot.appendChild(el("span", "foot-stat", "示例"));
  const link = document.createElement("a");
  link.href = p.url || "#";
  link.target = "_blank";
  link.rel = "noopener";
  link.textContent = "打开原动态 ↗";
  foot.appendChild(link);
  card.appendChild(foot);

  return card;
}

function renderPosts(posts, demo) {
  const list = $("postList");
  list.innerHTML = "";

  const meta = state.meta || {};
  const newCount = posts.filter((p) => p.is_new).length;
  $("footStat").textContent = demo ? "预览模式" : `已缓存 ${posts.length} 条`;
  const sub = $("feedSub");
  if (!posts.length) {
    sub.textContent = demo ? "还没有真实数据" : "还没有抓到动态";
  } else {
    sub.textContent = demo
      ? `示例数据 · ${posts.length} 条`
      : `共 ${posts.length} 条${newCount ? ` · ${newCount} 条未读` : " · 全部已读"}`;
  }

  if (!posts.length) {
    const box = el("div", "empty");
    const icon = el("div", "icon");
    icon.innerHTML =
      '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"><path d="M4 5h16v14H4z"/><path d="M4 9h16M8 13h8M8 16h5"/></svg>';
    box.appendChild(icon);
    box.appendChild(el("h3", null, "还没有内容"));
    box.appendChild(
      el("p", null, "填好 Cookie 之后点「立即检查」，第一次会把已有的说说读进来做基线，之后新增的才会提醒你。")
    );
    list.appendChild(box);
    return;
  }

  posts.forEach((p) => list.appendChild(buildPost(p)));
}

/* ---------------- 数据加载 ---------------- */
async function api(path, opts) {
  const res = await fetch(path, Object.assign({ headers: { "Content-Type": "application/json" } }, opts));
  let data = {};
  try {
    data = await res.json();
  } catch (e) {}
  if (!res.ok) throw new Error(data.error || `请求失败 (${res.status})`);
  return data;
}

async function loadStatus() {
  const data = await api("/api/status");
  state.config = data.config;
  state.meta = data.meta;
  state.demo = data.demo;
  state.nextCheckIn = data.next_check_in;
  renderState();
  renderTarget();
  renderChips();
  renderLogs(data.logs);
}

async function loadPosts(notify = true) {
  const data = await api("/api/posts");
  const posts = data.posts || [];

  if (notify && !state.firstLoad && !data.demo) {
    const fresh = posts.filter((p) => !state.knownIds.has(p.id));
    if (fresh.length) {
      fresh.slice(0, 3).forEach((p) => browserNotify(p));
      if (fresh.length > 3) toast(`有 ${fresh.length} 条新动态`);
    }
  }

  posts.forEach((p) => state.knownIds.add(p.id));
  state.firstLoad = false;
  renderPosts(posts, data.demo);
  return posts;
}

async function refresh(notify = true) {
  try {
    await loadStatus();
    await loadPosts(notify);
  } catch (e) {
    console.error(e);
  }
}

/* ---------------- 浏览器通知 ---------------- */
function browserNotify(p) {
  if (!(state.config || {}).notify_browser) return;
  if (!("Notification" in window) || Notification.permission !== "granted") return;
  const body = cleanText(p.text).slice(0, 80) || "发了一条新动态";
  const n = new Notification(`${(state.config || {}).nickname || "QQ 空间"} 有新动态`, {
    body,
    tag: p.id,
    silent: false,
  });
  n.onclick = () => {
    window.focus();
    if (p.url) window.open(p.url, "_blank");
  };
}

async function askNotify() {
  if (!("Notification" in window)) return;
  if (Notification.permission === "default") {
    try {
      await Notification.requestPermission();
    } catch (e) {}
  }
}

/* ---------------- 操作 ---------------- */
async function saveTarget() {
  const btn = $("saveTargetBtn");
  const qq = $("targetQQ").value.trim();
  const interval = parseInt($("interval").value, 10) || 30;
  if (!/^\d{5,12}$/.test(qq)) return toast("QQ 号看起来不对，应该是 5-12 位数字", "bad");

  btn.disabled = true;
  try {
    await api("/api/config", { method: "POST", body: JSON.stringify({ target_qq: qq, interval_minutes: interval }) });
    toast("监控对象已更新", "ok");
    await refresh(false);
  } catch (e) {
    toast(e.message, "bad");
  } finally {
    btn.disabled = false;
  }
}

async function saveCookie() {
  const raw = $("cookieInput").value.trim();
  if (!raw) return toast("请先粘贴 Cookie", "bad");
  const btn = $("saveCookieBtn");
  btn.disabled = true;

  try {
    await api("/api/config", { method: "POST", body: JSON.stringify({ cookie: raw }) });
    $("cookieInput").value = "";
    toast("已保存，正在读取空间…", "ok");
    await askNotify();
    await refresh(false);
    setTimeout(() => runCheck(true), 600);
  } catch (e) {
    toast(e.message, "bad");
  } finally {
    btn.disabled = false;
  }
}

async function savePush() {
  const url = $("webhookInput").value.trim();
  try {
    await api("/api/config", { method: "POST", body: JSON.stringify({ webhook_url: url }) });
    toast(url ? "推送地址已保存" : "已清空推送地址", "ok");
    await loadStatus();
  } catch (e) {
    toast(e.message, "bad");
  }
}

async function runCheck(silent = false) {
  if (state.checking) return;
  state.checking = true;
  const btn = $("checkBtn");
  btn.disabled = true;
  $("progress").style.display = "block";
  if (!silent) toast("正在检查…");

  try {
    const res = await api("/api/check", { method: "POST" });
    if (!res.ok) {
      toast(res.error || "检查失败", "bad");
    } else if (res.baseline) {
      toast(`已建立基线，读到 ${res.count} 条历史动态`, "ok");
    } else if (res.new_count) {
      toast(`发现 ${res.new_count} 条新动态`, "ok");
    } else {
      if (!silent) toast("检查完成，没有新动态");
    }
    await refresh(false);
    if (res.new_count) await loadPosts(true);
  } catch (e) {
    toast(e.message, "bad");
  } finally {
    state.checking = false;
    btn.disabled = false;
    $("progress").style.display = "none";
  }
}

async function testPush() {
  const btn = $("testPushBtn");
  btn.disabled = true;
  try {
    const res = await api("/api/push-test", { method: "POST" });
    toast(res.ok ? `已发送（${res.channel}），去手机上看看` : `失败：${res.info}`, res.ok ? "ok" : "bad");
    await loadStatus();
  } catch (e) {
    toast(e.message, "bad");
  } finally {
    btn.disabled = false;
  }
}

async function markRead() {
  await api("/api/posts/read", { method: "POST" });
  await loadPosts(false);
  toast("已全部标记为已读");
}

function exportMd() {
  const cfg = state.config || {};
  const cards = document.querySelectorAll("#postList .post");
  if (!cards.length) return toast("还没有内容可以导出", "bad");

  let md = `# ${cfg.nickname || cfg.target_qq} 的空间动态\n\n`;
  md += `> 导出时间：${new Date().toLocaleString("zh-CN")}\n\n`;

  document.querySelectorAll("#postList .post").forEach((card) => {
    const time = card.querySelector(".post-time")?.textContent || "";
    const text = card.querySelector(".post-text")?.textContent || "";
    md += `## ${time}\n\n${text}\n\n`;
    const imgs = card.querySelectorAll(".pics img");
    imgs.forEach((im) => (md += `![](${im.src})\n`));
    if (imgs.length) md += "\n";
    card.querySelectorAll(".comment").forEach((c) => (md += `- ${c.textContent}\n`));
    md += "\n---\n\n";
  });

  const blob = new Blob([md], { type: "text/markdown;charset=utf-8" });
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = `qzone-${cfg.target_qq}-${new Date().toISOString().slice(0, 10)}.md`;
  a.click();
  URL.revokeObjectURL(a.href);
  toast("已导出 Markdown", "ok");
}

/* ---------------- lightbox ---------------- */
function openLightbox(src) {
  $("lightboxImg").src = src;
  $("lightbox").classList.add("show");
}

/* ---------------- 绑定 ---------------- */
function bind() {
  $("saveTargetBtn").addEventListener("click", saveTarget);
  $("saveCookieBtn").addEventListener("click", saveCookie);
  $("savePushBtn").addEventListener("click", savePush);
  $("testPushBtn").addEventListener("click", testPush);
  $("checkBtn").addEventListener("click", () => runCheck(false));
  $("readBtn").addEventListener("click", markRead);
  $("exportBtn").addEventListener("click", exportMd);
  $("refreshLogsBtn").addEventListener("click", () => loadStatus().then(() => toast("已刷新")));

  $("cookieHelpBtn").addEventListener("click", () => $("cookieModal").classList.add("show"));
  $("closeModal").addEventListener("click", () => $("cookieModal").classList.remove("show"));
  $("cookieModal").addEventListener("click", (e) => {
    if (e.target.id === "cookieModal") $("cookieModal").classList.remove("show");
  });

  $("notifyToggle").addEventListener("change", async (e) => {
    await api("/api/config", { method: "POST", body: JSON.stringify({ notify_browser: e.target.checked }) });
    if (e.target.checked) await askNotify();
    await loadStatus();
  });

  $("pauseToggle").addEventListener("change", async (e) => {
    await api("/api/config", { method: "POST", body: JSON.stringify({ paused: e.target.checked }) });
    toast(e.target.checked ? "已暂停自动检查" : "已恢复监控");
    await loadStatus();
  });

  $("lightbox").addEventListener("click", () => $("lightbox").classList.remove("show"));
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") {
      $("lightbox").classList.remove("show");
      $("cookieModal").classList.remove("show");
    }
  });
}

async function boot() {
  bind();
  await refresh(false);
  state.pollTimer = setInterval(() => refresh(true), 20000);
}

boot();
