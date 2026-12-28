package dev.questrewind.android;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import dev.questrewind.core.UserError;

import java.io.IOException;

/** Opens Meta's own login page and picks up the session token once Meta sets it. The password is never read. */
public class LoginActivity extends Activity {
    private WebView web;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) { look(); }
        });
        setContentView(web);
        // Start signed out, so switching to another account works.
        CookieManager.getInstance().removeAllCookies(ok -> web.loadUrl("https://secure.oculus.com/"));
    }

    private void look() {
        for (String site : new String[]{"https://www.oculus.com", "https://secure.oculus.com"}) {
            String all = CookieManager.getInstance().getCookie(site);
            if (all == null) continue;
            for (String c : all.split(";")) {
                String t = c.trim();
                if (!t.startsWith("oc_ac_at=") || t.length() < 30) continue;
                try {
                    ((RewindApp) getApplication()).settings.setToken(t);
                    Toast.makeText(this, "Logged in", Toast.LENGTH_SHORT).show();
                } catch (IOException | UserError e) { Toast.makeText(this, "Could not save the login: " + e.getMessage(), Toast.LENGTH_LONG).show(); }
                // The app only needs the token, so do not leave a full web session behind.
                CookieManager.getInstance().removeAllCookies(null);
                WebStorage.getInstance().deleteOrigin("https://secure.oculus.com");
                finish();
                return;
            }
        }
    }

    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else super.onBackPressed(); }

    @Override protected void onDestroy() { web.destroy(); super.onDestroy(); }
}
