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

        Scheduler.schedule(this);
        askNotificationPermission();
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
        Scheduler.schedule(this);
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
