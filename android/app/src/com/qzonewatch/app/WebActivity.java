package com.qzonewatch.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * App 内的动态详情页。
 *
 * QQ 空间的评论接口对部分账号只回数量、不回正文，与其和私有接口较劲，
 * 不如用已经保存的登录态直接把原动态网页打开，评论一定看得全。
 */
public class WebActivity extends Activity {

    static final String EXTRA_URL = "url";
    static final String EXTRA_TITLE = "title";

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String url = getIntent().getStringExtra(EXTRA_URL);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title == null || title.length() == 0) title = "动态详情";
        if (url == null) {
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0A0B0D);

        // 顶栏
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF12151A);
        bar.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE6E9EE);
        t.setTextSize(14);
        bar.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = new TextView(this);
        close.setText("关闭");
        close.setTextSize(13);
        close.setTextColor(0xFF0C1712);
        close.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFDFEFE7);
        bg.setCornerRadius(dp(7));
        close.setBackground(bg);
        close.setPadding(dp(14), dp(7), dp(14), dp(7));
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(close);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setIndeterminate(true);
        pb.setVisibility(View.GONE);
        root.addView(pb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));

        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0B0D);

        // 万一空间不给网页版开门，至少留一条能走的路
        final TextView fallback = new TextView(this);
        fallback.setText("页面没加载出来 · 用系统浏览器打开");
        fallback.setTextColor(0xFF86B8E8);
        fallback.setTextSize(12.5f);
        fallback.setGravity(Gravity.CENTER);
        fallback.setPadding(dp(12), dp(10), dp(12), dp(10));
        fallback.setVisibility(View.GONE);
        fallback.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            android.net.Uri.parse(getIntent().getStringExtra(EXTRA_URL))));
                } catch (Exception ignored) {
                }
            }
        });        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        st.setBuiltInZoomControls(false);
        st.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // 去掉 "; wv" 标记，免得空间把页面降级成极简版
        st.setUserAgentString(st.getUserAgentString().replace("; wv", ""));

        injectCookie(url);

        final ProgressBar bar2 = pb;
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String u, android.graphics.Bitmap favicon) {
                android.util.Log.d("QzoneWatch", "web start " + u);
            }

            @Override
            public void onPageFinished(WebView view, String u) {
                bar2.setVisibility(View.GONE);
                android.util.Log.d("QzoneWatch", "web done " + u + " title=" + view.getTitle());
                try {
                    view.evaluateJavascript(
                            "(document.body&&document.body.innerText||'').replace(/\\s+/g,' ').slice(0,80)",
                            new android.webkit.ValueCallback<String>() {
                                public void onReceiveValue(String v) {
                                    android.util.Log.d("QzoneWatch", "web text " + v);
                                    // 空页：多半是空间对网页版做了限制，给个系统浏览器入口
                                    if (v == null || v.length() <= 2) {
                                        fallback.setVisibility(View.VISIBLE);
                                    }
                                }
                            });
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onReceivedError(WebView view, int code, String desc, String failingUrl) {
                android.util.Log.e("QzoneWatch",
                        "web error " + code + " " + desc + " " + failingUrl);
            }
        });
        web.setWebChromeClient(new WebChromeClient());
        root.addView(fallback, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        web.loadUrl(url);
    }

    /** 把监控用的登录态塞给 WebView，打开就是已登录状态，不用再登一次 */
    private void injectCookie(String url) {
        try {
            String cookie = new Store(this).cookie();
            if (cookie == null || cookie.length() == 0) return;

            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= 21) cm.setAcceptThirdPartyCookies(web, true);

            String[] hosts = {
                    "https://user.qzone.qq.com",
                    "https://h5.qzone.qq.com",
                    "https://qzone.qq.com",
                    "https://q1.qlogo.cn"
            };
            for (String h : hosts) {
                for (String part : cookie.split(";")) {
                    String kv = part.trim();
                    if (kv.length() == 0 || kv.indexOf('=') <= 0) continue;
                    cm.setCookie(h, kv + "; path=/");
                }
            }
            cm.flush();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
