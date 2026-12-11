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
    private final ExecutorService pool = Executors.newFixedThreadPool(3);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF0A0B0D);
        getWindow().setNavigationBarColor(0xFF0A0B0D);

        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0B0D);
        web.setOverScrollMode(WebView.OVER_SCROLL_NEVER);

        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setAllowFileAccess(true);
        st.setAllowContentAccess(true);
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        st.setSupportZoom(false);
        st.setBuiltInZoomControls(false);
        st.setTextZoom(100);
        st.setCacheMode(WebSettings.LOAD_NO_CACHE);
        st.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());

        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        ensureScheduled();
        syncService();
        maybeAskBattery();
        askNotificationPermission();
    }

    /** 只在没有下一次、或下一次已过期时才重排闹钟。每次回前台都重排会把时间一直往后推。 */
    private void ensureScheduled() {
        try {
            Store s = new Store(this);
            if (s.paused() || s.cookie().length() == 0) return;
            long next = s.nextRunAt();
            if (next <= 0 || next < System.currentTimeMillis()) {
                Scheduler.schedule(this);
            }
        } catch (Exception ignored) {
        }
    }

    /** 已登录且没暂停就挂上前台服务保活，否则撤掉 */
    private void syncService() {
        try {
            Store s = new Store(this);
            if (s.cookie().length() > 0 && !s.paused()) {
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
            if (s.cookie().length() == 0 || s.paused()) return;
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

    /** 回到前台立刻让页面拉一次最新数据，不用干等 20 秒轮询 */
    private void kickWebRefresh() {
        if (web == null) return;
        web.postDelayed(new Runnable() {
            public void run() {
                try {
                    web.evaluateJavascript(
                            "window.__forceRefresh && window.__forceRefresh()", null);
                } catch (Exception ignored) {
                }
            }
        }, 350);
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
