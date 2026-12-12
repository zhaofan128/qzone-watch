package com.qzonewatch.app;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/** 在 App 内登录 QQ 空间，登录完直接把 Cookie 取出来，省掉手动复制。 */
public class LoginActivity extends Activity {

    private WebView web;
    private String qq;
    private String startUrl;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        qq = Targets.firstQq(new Store(this));
        if (qq.length() == 0) qq = new Store(this).targetQq();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0A0B0D);

        // 顶部提示条
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF12151A);
        bar.setPadding(dp(16), dp(10), dp(12), dp(10));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t1 = new TextView(this);
        t1.setText("登录 QQ 空间");
        t1.setTextColor(0xFFE6E9EE);
        t1.setTextSize(14);
        TextView t2 = new TextView(this);
        t2.setText("给账号池加新号：直接登录另一个 QQ，登录后点「已完成」");
        t2.setTextColor(0xFF767E8A);
        t2.setTextSize(11);
        texts.addView(t1);
        texts.addView(t2);
        bar.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 换号：清掉当前 WebView 登录态，重新登另一个 QQ
        TextView switchBtn = new TextView(this);
        switchBtn.setText("换号");
        switchBtn.setTextSize(13);
        switchBtn.setTextColor(0xFFA5ADB9);
        switchBtn.setGravity(Gravity.CENTER);
        GradientDrawable sbg = new GradientDrawable();
        sbg.setColor(0xFF1A1E23);
        sbg.setCornerRadius(dp(7));
        switchBtn.setBackground(sbg);
        switchBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        switchBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startFresh();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = dp(8);
        bar.addView(switchBtn, slp);

        TextView done = new TextView(this);
        done.setText("已完成");
        done.setTextSize(13);
        done.setTextColor(0xFF0C1712);
        done.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFDFEFE7);
        bg.setCornerRadius(dp(7));
        done.setBackground(bg);
        done.setPadding(dp(14), dp(8), dp(14), dp(8));
        done.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finishLogin();
            }
        });
        bar.addView(done);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 网页
        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0B0D);
        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setUserAgentString(st.getUserAgentString().replace("; wv", ""));
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        st.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= 21) cm.setAcceptThirdPartyCookies(web, true);

        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        startUrl = "https://user.qzone.qq.com/" + qq;
        setContentView(root);
        startFresh();
    }

    /**
     * 进入登录页前先清空 WebView 的 Cookie。
     *
     * 否则点「+ 登录新账号」时，WebView 还是上一个号的登录态，
     * finishLogin 取到的也是旧号，账号池永远只有第一个账号。
     */
    private void startFresh() {
        final CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= 21) cm.setAcceptThirdPartyCookies(web, true);
        try {
            cm.removeAllCookies(new ValueCallback<Boolean>() {
                public void onReceiveValue(Boolean value) {
                    cm.flush();
                    runOnUiThread(new Runnable() {
                        public void run() {
                            web.loadUrl(startUrl);
                        }
                    });
                }
            });
        } catch (Exception e) {
            cm.flush();
            web.loadUrl(startUrl);
        }
    }

    private void finishLogin() {
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.flush();

            StringBuilder sb = new StringBuilder();
            String[] hosts = {
                    "https://user.qzone.qq.com",
                    "https://h5.qzone.qq.com",
                    "https://qzone.qq.com",
                    "https://qq.com"
            };
            for (String h : hosts) {
                String c = cm.getCookie(h);
                if (c != null && c.length() > 0) {
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(c);
                }
            }
            String cookie = sb.toString();

            if (!Api.hasLoginCookie(cookie)) {
                Toast.makeText(this, "还没有检测到登录状态，请先在页面里完成 QQ 登录",
                        Toast.LENGTH_LONG).show();
                return;
            }
            if (!cookie.contains("p_skey")) {
                // 只有 skey 也能用，但给个提示
                Toast.makeText(this, "已读取登录信息，如果稍后提示失效，可回到这里重新登录",
                        Toast.LENGTH_SHORT).show();
            }

            Store store = new Store(this);
            // 写进账号池；如果同一个号已经在池子里，就更新它的 Cookie 而不是重复添加
            String uin = Api.selfUin(cookie);
            JSONArray pool = Accounts.load(store);
            JSONObject existing = Accounts.byUin(pool, uin);
            boolean updated = false;
            if (existing != null) {
                try {
                    JSONObject patch = new JSONObject();
                    patch.put("cookie", cookie);
                    patch.put("enabled", true);
                    Accounts.update(store, existing.optString("id"), patch);
                    updated = true;
                } catch (Exception ignored) {
                }
            }
            if (!updated) {
                try {
                    Accounts.add(store, cookie, uin.length() > 0 ? ("账号 " + uin) : "", "");
                } catch (IllegalArgumentException e) {
                    String m = e.getMessage();
                    if (m == null || !m.contains("已经在列表里")) {
                        Toast.makeText(this, "保存失败：" + m, Toast.LENGTH_LONG).show();
                        return;
                    }
                }
            }
            // 同时保留 legacy 字段，WebView 取登录态时用得到
            store.setCookie(cookie);

            MainActivity.needReload = true;
            Toast.makeText(this, updated ? "账号已更新" : "账号已添加", Toast.LENGTH_SHORT).show();
            setResult(RESULT_OK);
            finish();
        } catch (Exception e) {
            Toast.makeText(this, "读取登录信息失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
