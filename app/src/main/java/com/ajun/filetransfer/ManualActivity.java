package com.ajun.filetransfer;

import android.annotation.SuppressLint;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

/** 内置使用说明：读取 assets/manual.html，跟随 App 深浅色。 */
public class ManualActivity extends AppCompatActivity {

    private WebView webView;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_manual);

        findViewById(R.id.iv_back).setOnClickListener(v -> finish());

        webView = findViewById(R.id.web_view);
        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.bg));
        webView.setVerticalScrollBarEnabled(false);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setTextZoom(100);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // 只信任本地说明页，其他链接一律不跳转
                Uri url = request == null ? null : request.getUrl();
                return url == null || !"file".equals(url.getScheme());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                applyTheme();
            }
        });

        webView.loadUrl("file:///android_asset/manual.html");
    }

    private boolean isNight() {
        int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    private void applyTheme() {
        if (webView == null) return;
        String theme = isNight() ? "dark" : "light";
        String js = "document.documentElement.setAttribute('data-theme','" + theme + "');"
                + "document.documentElement.style.backgroundColor='"
                + (isNight() ? "#080d18" : "#f4f6fb") + "';";
        try {
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyTheme();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.setVisibility(View.GONE);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
