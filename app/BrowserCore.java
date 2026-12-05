package jp.kinako.houseplus;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The browser itself, owned by PollService (not by the screen).
 * The WebView lives here so commands can run even when the app's screen
 * is closed. MainActivity only borrows the WebView to show it.
 * All WebView access happens on the main thread.
 */
public class BrowserCore {
    private final WebView web;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile CountDownLatch pageLatch;
    private volatile String status = "起動中";
    private int lastWidth = 1080;
    private int lastHeight = 1920;

    /** Must be constructed on the main thread. */
    public BrowserCore(Context appContext) {
        android.content.MutableContextWrapper wrap =
                new android.content.MutableContextWrapper(appContext);
        web = new WebView(wrap);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                CountDownLatch l = pageLatch;
                if (l != null) l.countDown();
                status = "表示中： " + view.getTitle();
                layoutIfDetached();
            }
        });
        layoutIfDetached();
        web.loadUrl("https://example.com");
    }

    public WebView getWebView() { return web; }

    public String getStatus() { return status; }

    public void setStatus(String s) { status = s; }

    /** Called by the activity when it shows the WebView. */
    public void onAttached(int width, int height) {
        if (width > 0 && height > 0) { lastWidth = width; lastHeight = height; }
    }

    private void layoutIfDetached() {
        if (web.getParent() == null) {
            web.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(lastWidth, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(lastHeight, android.view.View.MeasureSpec.EXACTLY));
            web.layout(0, 0, lastWidth, lastHeight);
        }
    }

    // ---------------- execution (called from the poll thread) ----------------

    private interface MainWork { JSONObject run() throws Exception; }

    private JSONObject onMain(final MainWork work) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<JSONObject> result = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        main.post(new Runnable() {
            @Override public void run() {
                try { result.set(work.run()); }
                catch (Exception e) { error.set(e); }
                finally { latch.countDown(); }
            }
        });
        if (!latch.await(30, TimeUnit.SECONDS)) throw new Exception("main thread timeout");
        if (error.get() != null) throw error.get();
        return result.get();
    }

    private String evalJs(final String script) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> out = new AtomicReference<>("");
        main.post(new Runnable() {
            @Override public void run() {
                web.evaluateJavascript(script, new ValueCallback<String>() {
                    @Override public void onReceiveValue(String value) {
                        out.set(value == null ? "" : value);
                        latch.countDown();
                    }
                });
            }
        });
        if (!latch.await(15, TimeUnit.SECONDS)) throw new Exception("JS timeout");
        String raw = out.get();
        if (raw.startsWith("\"")) {
            Object v = new JSONTokener(raw).nextValue();
            return v == null ? "" : String.valueOf(v);
        }
        return raw;
    }

    private JSONObject pageInfo() throws Exception {
        String json = evalJs("JSON.stringify({title: document.title, url: location.href})");
        return new JSONObject(json);
    }

    public JSONObject execute(String op, JSONObject args) throws Exception {
        switch (op) {
            case "open": {
                final String url = args.getString("url");
                pageLatch = new CountDownLatch(1);
                main.post(new Runnable() {
                    @Override public void run() { web.loadUrl(url); }
                });
                pageLatch.await(20, TimeUnit.SECONDS);
                Thread.sleep(600);
                return pageInfo();
            }
            case "title":
                return pageInfo();
            case "read": {
                String json = evalJs("JSON.stringify({title: document.title, url: location.href,"
                        + " text: (document.body ? document.body.innerText : '').slice(0, 8000)})");
                return new JSONObject(json);
            }
            case "tap": {
                String text = args.getString("text");
                String script = "(function(t){"
                        + "var els = document.querySelectorAll('a,button,input[type=submit],input[type=button],[role=button],summary');"
                        + "for (var i=0;i<els.length;i++){var e=els[i];"
                        + "var label = (e.innerText || e.value || e.getAttribute('aria-label') || e.getAttribute('title') || '').trim();"
                        + "var r = e.getBoundingClientRect();"
                        + "if (label.indexOf(t) >= 0 && r.width > 0 && r.height > 0){ e.click(); return JSON.stringify({found:true, matched: label.slice(0,80)}); }}"
                        + "return JSON.stringify({found:false});"
                        + "})(" + JSONObject.quote(text) + ")";
                String json = evalJs(script);
                JSONObject r = new JSONObject(json);
                Thread.sleep(1500);
                JSONObject info = pageInfo();
                r.put("title", info.optString("title"));
                r.put("url", info.optString("url"));
                return r;
            }
            case "type": {
                String text = args.getString("text");
                String into = args.optString("into", "");
                String script = "(function(t, into){"
                        + "var els = Array.prototype.slice.call(document.querySelectorAll('input,textarea,[contenteditable=true]'))"
                        + ".filter(function(e){var r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && !e.disabled && e.type !== 'hidden';});"
                        + "var el = null;"
                        + "if (into) { el = els.filter(function(e){ return ((e.placeholder||'') + (e.name||'') + (e.getAttribute('aria-label')||'')).indexOf(into) >= 0; })[0] || null; }"
                        + "if (!el) el = document.activeElement && els.indexOf(document.activeElement) >= 0 ? document.activeElement : els[0];"
                        + "if (!el) return JSON.stringify({ok:false, error:'no input found'});"
                        + "el.focus();"
                        + "if (el.isContentEditable) { document.execCommand('selectAll', false, null); document.execCommand('insertText', false, t); }"
                        + "else { var setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value');"
                        + " if (setter && setter.set) { setter.set.call(el, t); } else { el.value = t; }"
                        + " el.dispatchEvent(new Event('input', {bubbles:true})); el.dispatchEvent(new Event('change', {bubbles:true})); }"
                        + "return JSON.stringify({ok:true});"
                        + "})(" + JSONObject.quote(text) + ", " + JSONObject.quote(into) + ")";
                return new JSONObject(evalJs(script));
            }
            case "submit": {
                String script = "(function(){"
                        + "var f = null;"
                        + "if (document.activeElement && document.activeElement.form) f = document.activeElement.form;"
                        + "if (!f) f = document.querySelector('form');"
                        + "if (!f) return JSON.stringify({ok:false, error:'no form'});"
                        + "if (f.requestSubmit) f.requestSubmit(); else f.submit();"
                        + "return JSON.stringify({ok:true});"
                        + "})()";
                JSONObject r = new JSONObject(evalJs(script));
                Thread.sleep(1800);
                JSONObject info = pageInfo();
                r.put("title", info.optString("title"));
                r.put("url", info.optString("url"));
                return r;
            }
            case "screenshot": {
                return onMain(new MainWork() {
                    @Override public JSONObject run() throws Exception {
                        layoutIfDetached();
                        int w = web.getWidth(), h = web.getHeight();
                        if (w <= 0 || h <= 0) { w = lastWidth; h = lastHeight; }
                        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        web.draw(new Canvas(bmp));
                        float scale = Math.min(1f, 720f / w);
                        Bitmap small = Bitmap.createScaledBitmap(bmp,
                                Math.round(w * scale), Math.round(h * scale), true);
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        small.compress(Bitmap.CompressFormat.JPEG, 65, baos);
                        String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                        return new JSONObject()
                                .put("image_jpeg_base64", b64)
                                .put("width", small.getWidth())
                                .put("height", small.getHeight());
                    }
                });
            }
            case "back": {
                onMain(new MainWork() {
                    @Override public JSONObject run() {
                        if (web.canGoBack()) web.goBack();
                        return new JSONObject();
                    }
                });
                Thread.sleep(1200);
                return pageInfo();
            }
            default:
                throw new Exception("unknown op: " + op);
        }
    }
}
