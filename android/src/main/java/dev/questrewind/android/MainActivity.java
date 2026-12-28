package dev.questrewind.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;

import java.io.IOException;

/** Shows the shared web UI, served by this same app. */
public class MainActivity extends Activity {
    private static final int PICK = 1;
    static MainActivity current;
    private WebView web;
    private ValueCallback<Uri[]> picking;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        final RewindApp app = (RewindApp) getApplication();
        final String address;
        try { address = app.address(); }
        catch (IOException e) {
            TextView t = new TextView(this);
            t.setText("Quest Rewind could not start: " + e.getMessage());
            setContentView(t);
            return;
        }
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                if (r.getUrl().toString().startsWith(address)) return false;
                // Other sites open in the browser, never next to the app's access key.
                try { startActivity(new Intent(Intent.ACTION_VIEW, r.getUrl())); } catch (ActivityNotFoundException e) { /* no browser */ }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (picking != null) picking.onReceiveValue(null);
                picking = cb;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                try { startActivityForResult(i, PICK); } catch (ActivityNotFoundException e) { picking = null; return false; }
                return true;
            }
        });
        setContentView(web);
        web.loadUrl(address + "#key=" + app.settings.key());
        startForegroundService(new Intent(this, KeepAliveService.class));
    }

    @Override protected void onResume() { super.onResume(); current = this; }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        if (web != null) web.destroy();
        super.onDestroy();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request != PICK || picking == null) return;
        picking.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
        picking = null;
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }
}
