package com.qzonewatch.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    static boolean needReload = false;

    private WebView web;
    private final ExecutorService pool = Executors.newFixedThreadPool(5);
    private final android.os.Handler pushHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean pushing = false;

    /**
     * 每 10 秒把最新状态主动推给网页。
     *
     * WebView 里的 setInterval 在部分系统/省电策略下会被冻结，界面就会出现
     * 「心跳一直停在同一秒，切到后台再回来才跳一下」。原生这边用 Handler 推，
     * 不依赖网页计时器，网页解冻的第一时间就能拿到最新数字。
     */
    private final Runnable pushTick = new Runnable() {
        public void run() {
            if (pushing) return;
            pushing = true;
            try {
                pool.execute(new Runnable() {
                    public void run() {
                        final String js;
                        try {
                            JSONObject st = Router.handle(MainActivity.this, "/api/status", "{}");
                            js = "window.__pushStatus&&window.__pushStatus("
                                    + JSONObject.quote(st.toString()) + ")";
                        } catch (Throwable t) {
                            pushing = false;
                            return;
                        }
                        runOnUiThread(new Runnable() {
                            public void run() {
                                try {
                                    if (web != null) web.evaluateJavascript(js, null);
                                } catch (Exception ignored) {
                                }
                                pushing = false;
                            }
                        });
                    }
                });
            } catch (Exception e) {
                pushing = false;
            }
            pushHandler.postDelayed(this, 10000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF0A0B0D);
        getWindow().setNavigationBarColor(0xFF0A0B0D);

        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0B0D);
        web.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        web.setHorizontalScrollBarEnabled(false);
        web.setVerticalScrollBarEnabled(false);

        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setAllowFileAccess(true);
        st.setAllowContentAccess(true);
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        st.setSupportZoom(false);
        st.setBuiltInZoomControls(false);
        st.setDisplayZoomControls(false);
        st.setTextZoom(100);
        // 必须用默认缓存：LOAD_NO_CACHE 会让头像、缩略图每次重绘都重新下载，
        // 滚动时刚进入视口的图片全是空白，线程和网络一起拖慢渲染。
        st.setCacheMode(WebSettings.LOAD_DEFAULT);
        st.setLoadsImagesAutomatically(true);
        st.setBlockNetworkImage(false);
        st.setMediaPlaybackRequiresUserGesture(true);
        // 离屏预栅格化：滚动时下一屏提前光栅化，显著减少首帧掉帧（API 23+）
        st.setOffscreenPreRaster(true);
        st.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());

        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        ensureScheduled();
        askNotificationPermission();
    }

    /** 按「上次检查 + 间隔」重排。这个计算是幂等的，不会因为多开几次 App 就把时间往后推。 */
    private void ensureScheduled() {
        try {
            Store s = new Store(this);
            if (s.paused() || !s.hasUsableAccount()) return;
            Scheduler.schedule(this);
        } catch (Exception ignored) {
        }
    }

    /** 已登录且没暂停就挂上前台服务保活，否则撤掉 */
    private void syncService() {
        try {
            Store s = new Store(this);
            if (s.hasUsableAccount() && !s.paused()) {
                MonitorService.start(this);
            } else {
                MonitorService.stop(this);
            }
        } catch (Exception ignored) {
        }
    }

    /** 首次配置后问一次「允许后台运行」，国产机收不到提醒多半是这里没放行 */
    private void maybeAskBattery() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            Store s = new Store(this);
            if (!s.hasUsableAccount() || s.paused()) return;
            if (s.flag("battery_asked", false)) return;
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            s.putFlag("battery_asked", true);
            Intent i = new Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception ignored) {
        }
    }

    /**
     * 回到前台立刻联网检查一次。
     *
     * 注意这里调的是 __checkNow 而不是 __forceRefresh：后者只读本地缓存，
     * 联网不跑，所以以前打开 App 看到的一直是上次的旧内容。
     */
    private void kickWebRefresh() {
        if (web == null) return;
        web.postDelayed(new Runnable() {
            public void run() {
                try {
                    web.evaluateJavascript(
                            "window.__checkNow && window.__checkNow(false)", null);
                } catch (Exception ignored) {
                }
            }
        }, 350);
    }

    /** 是否已豁免电池优化——没豁免的话 Doze 会把 5 分钟间隔压成 9 分钟以上 */
    static boolean batteryOk(Activity a) {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) a.getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(a.getPackageName());
        } catch (Exception e) {
            return true;
        }
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                try {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
                } catch (Exception ignored) {
                }
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (needReload && web != null) {
            needReload = false;
            web.reload();
        }
        ensureScheduled();
        syncService();
        kickWebRefresh();

        // 页面活着的时候每 10 秒推一次状态，别指望网页自己的定时器
        pushHandler.removeCallbacks(pushTick);
        pushHandler.postDelayed(pushTick, 3000);
    }

    @Override
    protected void onPause() {
        pushHandler.removeCallbacks(pushTick);
        super.onPause();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        try {
            pool.shutdownNow();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    /** 暴露给网页的接口。 */
    public class Bridge {

        @JavascriptInterface
        public String state() {
            return Router.handle(MainActivity.this, "/api/status", "{}").toString();
        }

        @JavascriptInterface
        public String posts() {
            return Router.handle(MainActivity.this, "/api/posts", "{}").toString();
        }

        @JavascriptInterface
        public String platform() {
            return "android";
        }

        @JavascriptInterface
        public void openNotifySettings() {
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName());
                startActivity(i);
            } catch (Exception ignored) {
            }
        }

        /** 申请忽略电池优化。国产机上这一步比什么都管用。 */
        @JavascriptInterface
        public void openBatterySettings() {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        if (Build.VERSION.SDK_INT >= 23) {
                            Intent i = new Intent(
                                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                            i.setData(android.net.Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                            return;
                        }
                    } catch (Exception ignored) {
                    }
                    try {
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        /** 直接打开本应用的系统详情页，自启动/后台限制都在附近 */
        @JavascriptInterface
        public void openAppSettings() {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                        i.setData(android.net.Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void post(final String path, final String body, final String cb) {
            pool.execute(new Runnable() {
                public void run() {
                    JSONObject res = Router.handle(MainActivity.this, path, body);
                    final String js = "window.__native&&window.__native("
                            + JSONObject.quote(cb) + "," + JSONObject.quote(res.toString()) + ")";
                    runOnUiThread(new Runnable() {
                        public void run() {
                            try {
                                web.evaluateJavascript(js, null);
                            } catch (Exception ignored) {
                            }
                        }
                    });
                }
            });
        }

        @JavascriptInterface
        public void openLogin() {
            runOnUiThread(new Runnable() {
                public void run() {
                    startActivity(new Intent(MainActivity.this, LoginActivity.class));
                }
            });
        }

        /** App 内打开：沿用已保存的登录态，看评论不用再登一次 */
        @JavascriptInterface
        public void openInner(final String url) {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        Intent i = new Intent(MainActivity.this, WebActivity.class);
                        i.putExtra(WebActivity.EXTRA_URL, url);
                        i.putExtra(WebActivity.EXTRA_TITLE, "动态详情");
                        startActivity(i);
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW,
                                    android.net.Uri.parse(url)));
                        } catch (Exception ignored) {
                        }
                    }
                }
            });
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void share(final String title, final String text) {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_SEND);
                        i.setType("text/plain");
                        i.putExtra(Intent.EXTRA_SUBJECT, title);
                        i.putExtra(Intent.EXTRA_TEXT, text);
                        startActivity(Intent.createChooser(i, "导出到"));
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }
}
