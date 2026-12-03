package io.github.memoriturus.morimail;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;

/** Embedded admin panel (mailadmin): accounts, passwords, and aliases. */
public class AdminActivity extends Activity {
    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ServerConfig.init(this);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient());
        String adminUrl = ServerConfig.adminUrl(this);
        if (adminUrl == null || !adminUrl.startsWith("https://")) {
            TextView tip = Ui.label(this, "No admin URL set yet. Add one in Settings (must start with https://).", 15, Ui.MUTED, false);
            tip.setPadding(Ui.dp(this, 22), Ui.dp(this, 22), Ui.dp(this, 22), Ui.dp(this, 22));
            setContentView(tip);
            return;
        }
        web.loadUrl(adminUrl);
        setContentView(web);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
