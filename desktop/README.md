# 桌面网页版

跑在自己电脑上的版本：按固定间隔读某个 QQ 号的说说，发现新内容就记下来、推到手机上。

- 界面在浏览器里，数据存在本地 `data/state.json`，不经过任何第三方服务器
- 支持浏览器通知 + 手机推送（Server酱 / Bark / 企业微信 / 钉钉 / 飞书 / 任意 webhook）
- 第一次运行会把已有说说读进来做「基线」，不会把历史内容当成新动态轰炸你

---

## 三步开始

### 1. 启动

**Windows**：双击 `启动.bat`
**macOS / Linux**：在终端执行

```bash
chmod +x start.sh && ./start.sh
```

或者手动：

```bash
pip3 install -r requirements.txt
python3 app.py
```

然后打开 <http://127.0.0.1:8000>。

### 2. 填 Cookie

打开页面上「登录状态」右边的 **怎么获取**，里面有截图级步骤。简单说：

1. 浏览器登录 QQ 空间，打开 `https://user.qzone.qq.com/要监控的QQ号`，**确认能看到说说**
2. `F12` → Network → 刷新页面 → 点任意 `qzone.qq.com` 请求
3. 复制 Request Headers 里 `Cookie:` 后面那一整串
4. 粘到页面里，点「保存并启用」

保存后会自动检查一次。第一次是建立基线，之后每隔 N 分钟比对一次。

### 3. 配推送（可选）

在「推送」里填机器人地址，点「发条测试」验证。

| 通道 | 地址格式 |
| --- | --- |
| Server 酱 | `https://sctapi.ftqq.com/SCTxxxx.send` |
| Bark | `https://api.day.app/你的KEY` |
| 企业微信机器人 | `https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=xxx` |
| 钉钉机器人 | `https://oapi.dingtalk.com/robot/send?access_token=xxx` |
| 飞书机器人 | `https://open.feishu.cn/open-apis/bot/v2/hook/xxx` |

地址是按域名自动识别的，直接粘贴完整链接即可。

---

## 让它一直跑

监控需要程序在运行。三个办法，按省事程度排：

**A. 窗口别关**（最简单）
`启动.bat` 的黑窗口一直开着，就是一直在监控。电脑睡眠时会停，醒来继续。

**B. 开机自启（Windows）**
按 `Win + R` 输入 `shell:startup`，把 `启动.bat` 的快捷方式丢进去。

**C. 用系统计划任务定时跑一次**（不需要常驻）
适合「一天看几次就行」的场景：

```bash
python3 app.py --once
```

- Windows：任务计划程序 → 创建基本任务 → 每天 / 每 2 小时 → 启动程序选 `pythonw.exe`，参数 `app.py --once`
- macOS / Linux：`crontab -e` 加一行

```
0 */2 * * * cd /你的路径/desktop && /usr/bin/python3 app.py --once
```

`--once` 模式只检查一次、发现新动态就推送、然后退出。它不会启动网页，所以配置要先在网页里存好。

---

## 关于能不能看到内容

这个工具**不做任何绕过**，它只是用你给的登录状态去读接口，能看到什么完全取决于这个账号本身的权限：

- 空间是公开的 → 任何登录账号都能读
- 空间是「仅好友可见」→ 登录用的账号必须是他的好友
- 空间是「仅自己可见」→ 读不到，这个工具也帮不了

如果页面一直报「登录态失效或没有访问权限」，基本就是上面第二种情况，换一个有权限的账号即可。

---

## 已知限制

- **Cookie 会过期**，通常几天到几周。报「请先登录空间」时，重新复制一次就行。
- **接口不是官方的**。QQ 空间没有开放 API，这里用的是网页端自己调的接口，腾讯随时可能改，改了就得到 `qqzone.py` 里调。
- **间隔别设太短**。低于 10 分钟容易触发风控，建议 30 分钟起。页面最低限制 5 分钟，但不建议。
- **只抓最近 30 条**做比对。如果他一天发几十条，理论上可能漏，实际几乎不会。

---

## 文件说明

```
desktop/
├── app.py           启动入口、网页接口、定时调度
├── qqzone.py        说说接口抓取与解析
├── notifier.py      各推送通道
├── storage.py       本地 JSON 存储
├── static/          前端页面
├── data/state.json  配置和动态缓存（含 Cookie，别外发）
└── 启动.bat / start.sh
```
