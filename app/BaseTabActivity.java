package jp.kinako.houseplus;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;

// One tab = one activity in its own process, with its own WebView data
// directory (setDataDirectorySuffix). That is what keeps the three Muse
// logins fully separate: cookies / storage never share a directory.
public abstract class BaseTabActivity extends Activity {

    protected abstract int tabIndex(); // 1..3

    private WebView webView;
    private boolean pendingExternalReturn;
    private boolean handoffWentBackground;
    private ValueCallback<Uri[]> filePathCallback;
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private Button[] tabButtons = new Button[3];
    private LinearLayout tabBar;
    private static boolean suffixSet; // per-process static

    private static Class<?> classForTab(int i) {
        switch (i) {
            case 2: return Tab2Activity.class;
            case 3: return Tab3Activity.class;
            default: return Tab1Activity.class;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // v0.5: plain adjustResize, the standard browser behaviour. The
        // hand-rolled pans of v0.3/v0.4 hid the input entirely on the user's
        // Fold, so all manual shifting is gone.
        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        // Must run before the first WebView exists in this process.
        if (!suffixSet) {
            try {
                WebView.setDataDirectorySuffix("tab" + tabIndex());
            } catch (IllegalStateException ignored) {
                // Already set in this process; that is the same suffix.
            }
            suffixSet = true;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        webView = new WebView(this);
        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom tab bar: one tap switches tabs, long press renames a tab.
        tabBar = new LinearLayout(this);
        LinearLayout bar = tabBar;
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Color.parseColor("#F3E9D7"));
        bar.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 1; i <= 3; i++) {
            final int target = i;
            Button b = new Button(this);
            // Bar buttons must never steal focus from the chat input.
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
            b.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (i != tabIndex()) {
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { switchTab(target); }
                });
            }
            b.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    showRenameDialog(target);
                    return true;
                }
            });
            tabButtons[i - 1] = b;
            bar.addView(b);
        }
        refreshTabLabels();
        // House-plus addition: a 4th bar button that opens the link
        // screen (the relay-controlled browser living in the :link
        // process). The house itself stays exactly as it was.
        Button link = new Button(this);
        link.setFocusable(false);
        link.setFocusableInTouchMode(false);
        link.setText("リンク");
        link.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        link.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent intent = new Intent(BaseTabActivity.this, LinkActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(intent);
            }
        });
        bar.addView(link);
        Button reload = new Button(this);
        reload.setFocusable(false);
        reload.setFocusableInTouchMode(false);
        reload.setText("再読込");
        reload.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f));
        reload.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (webView != null) webView.reload(); }
        });
        bar.addView(reload);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        // House-plus: opening any house screen starts the link service
        // (in its own :link process) so commands are waited for without
        // the wake link — unless the user turned link-wait OFF on the
        // link screen. No-op then.
        PollService.ensureStarted(this);

        // Keyboard handling, take 3: no manual shifting at all. v0.5 uses
        // plain windowSoftInputMode=adjustResize (set in the manifest), the
        // standard browser way — the WebView shrinks and the page lays out
        // above the keyboard in both folded and unfolded states.
        // The v0.1 keyboard loop is believed to have been the tab-bar
        // buttons stealing focus on relayout; the buttons have been
        // non-focusable since v0.2, which also cured the loop under
        // adjustPan. The hand-rolled pans in v0.3/v0.4 mis-measured on
        // the user's Fold and hid the input entirely, so they are removed.

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // Hardening (explicit, v0.6): pages in this app never need the
        // phone's files or content providers.
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setDatabaseEnabled(true);
        settings.setSupportMultipleWindows(false);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) {
                    return false;
                }
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    if (isInternalHost(uri.getHost())) {
                        return false; // stay inside
                    }
                    // Redirect chains stay inside: the sign-in flow bounces
                    // through them (the v0.1 passcode error came from sending
                    // an auth step out to Chrome; the auth hosts themselves
                    // are on the internal list above).
                    // Audit fix (v1.0): but a redirect that starts from a
                    // muse.ai content page and lands on an outside host is a
                    // link shim, not sign-in — send it to Chrome like a tap.
                    if (request.isRedirect()) {
                        String currentHost = view.getUrl() != null
                                ? Uri.parse(view.getUrl()).getHost() : null;
                        boolean fromContent = currentHost != null
                                && (currentHost.equals("muse.ai")
                                        || currentHost.endsWith(".muse.ai"));
                        if (!fromContent) {
                            return false;
                        }
                    }
                    // Everything else to an outside host leaves to Chrome —
                    // including link taps that the muse.ai page opens through
                    // its own scripts, which arrive with hasGesture=false
                    // and in v0.5 wrongly loaded Yahoo inside the app.
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        // The muse.ai page reacts to the link tap by changing
                        // its own state, which left a blank page behind when
                        // returning from Chrome (v0.7/v0.8). Remember the
                        // handoff so onResume can repair it.
                        pendingExternalReturn = true;
                    } catch (Exception ignored) {
                        return false; // no browser available: load inside
                    }
                    return true;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        // File uploads (v0.7): muse.ai's attach button uses a standard
        // file input. Without a WebChromeClient the tap did nothing at
        // all — uploads never worked in v0.1-v0.6. This is separate from
        // setAllowFileAccess(false), which only stops pages from reading
        // file:// content on their own; files the user picks here are
        // handed to the page through this callback, as intended.
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl("https://muse.ai/");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != FILE_CHOOSER_REQUEST || filePathCallback == null) {
            return;
        }
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                results = new Uri[n];
                for (int i = 0; i < n; i++) {
                    results[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
    }

    // muse.ai itself plus the sign-in detour hosts. The login flow must stay
    // inside or it breaks (confirmed by the experiment build); only ordinary
    // page links go outside.
    private static boolean isInternalHost(String host) {
        if (host == null) return false;
        return host.equals("muse.ai") || host.endsWith(".muse.ai")
                || host.equals("meta.ai") || host.endsWith(".meta.ai")
                || host.equals("meta.com") || host.endsWith(".meta.com")
                || host.equals("facebook.com") || host.endsWith(".facebook.com")
                || host.equals("accounts.google.com")
                || host.equals("appleid.apple.com");
    }

    // Tab names live in one shared file: every tab process reads/writes the
    // same file, so a rename shows up in the other tabs' bars too.
    private File namesFile() {
        return new File(getFilesDir(), "tabnames.properties");
    }

    // Tab names are read on every onResume via refreshTabLabels(); cache
    // them and only re-read when the file actually changed (another tab
    // process may have renamed). Audit fix v1.0 (was: 3 file reads per
    // refresh on the UI thread).
    private static Properties cachedNames;
    private static long cachedNamesMtime = -1;

    private Properties loadNames() {
        File f = namesFile();
        long mtime = f.exists() ? f.lastModified() : -1;
        if (cachedNames != null && mtime == cachedNamesMtime) {
            return cachedNames;
        }
        Properties p = new Properties();
        if (f.exists()) {
            try {
                FileInputStream in = new FileInputStream(f);
                p.load(in);
                in.close();
            } catch (Exception ignored) {
            }
        }
        cachedNames = p;
        cachedNamesMtime = mtime;
        return p;
    }

    private String tabName(int i) {
        String name = loadNames().getProperty("tab" + i);
        if (name == null || name.trim().isEmpty()) {
            return "タブ" + i;
        }
        return name;
    }

    private void saveTabName(int i, String name) {
        try {
            Properties p = loadNames();
            p.setProperty("tab" + i, name);
            FileOutputStream out = new FileOutputStream(namesFile());
            p.store(out, "Muse house tab names");
            out.close();
            cachedNames = p;
            cachedNamesMtime = namesFile().lastModified();
        } catch (Exception ignored) {
        }
    }

    private void refreshTabLabels() {
        for (int i = 1; i <= 3; i++) {
            Button b = tabButtons[i - 1];
            if (b == null) continue;
            if (i == tabIndex()) {
                b.setText("● " + tabName(i));
                b.setTypeface(null, Typeface.BOLD);
                b.setTextColor(Color.parseColor("#5B4636"));
                b.setBackgroundColor(Color.parseColor("#E7CD9F"));
            } else {
                b.setText(tabName(i));
                b.setTypeface(null, Typeface.NORMAL);
                b.setTextColor(Color.parseColor("#5B4636"));
                b.setBackgroundColor(Color.TRANSPARENT);
            }
        }
    }

    private void showRenameDialog(final int target) {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(tabName(target));
        input.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("タブ" + target + " の名前")
                .setMessage("そのタブで使う Muse の名前など、好きな名前を付けられます。")
                .setView(input)
                .setPositiveButton("変更", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String name = input.getText().toString().trim();
                        if (!name.isEmpty()) {
                            // Truncate by code points so an emoji's
                            // surrogate pair is never split (audit v1.0).
                            if (name.codePointCount(0, name.length()) > 12) {
                                name = name.substring(0, name.offsetByCodePoints(0, 12));
                            }
                            saveTabName(target, name);
                            refreshTabLabels();
                        }
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void switchTab(int target) {
        Intent intent = new Intent(this, classForTab(target));
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // Fallback for devices/flows that deliver Back without a key event
    // (audit v1.0). onKeyDown consumes the key when it handles it, so the
    // two paths never both fire for one press.
    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        if (pendingExternalReturn) {
            // We really did go to background behind the external app;
            // arm the v0.9 blank-page repair for the return (audit v1.0:
            // the flag alone could misfire on a mere tab switch).
            handoffWentBackground = true;
        }
        // v1.0 (audit): symmetric lifecycle again. The Chrome-return
        // blank page turned out to be the muse.ai page's own empty state
        // (repaired by the check in onResume), not the pause — so pause
        // the WebView properly and stop wasting battery in background.
        if (webView != null) webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshTabLabels();
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
            // v1.0 (audit + the user's tab-switch lag report): the forced
            // detach/re-attach now runs ONLY when returning from an
            // external app, not on every resume — plain tab switches no
            // longer pay the repaint cost.
            if (pendingExternalReturn && handoffWentBackground) {
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) {
                    int index = parent.indexOfChild(webView);
                    ViewGroup.LayoutParams lp = webView.getLayoutParams();
                    parent.removeView(webView);
                    parent.addView(webView, index, lp);
                }
            }
            webView.invalidate();
        }
        // Repair after returning from Chrome (v0.9): if the page the
        // muse.ai app left behind renders as empty, step back once —
        // exactly what the user did by hand with the Back button. Runs only
        // when the handoff really took us to background (audit v1.0).
        if (pendingExternalReturn && handoffWentBackground && webView != null) {
            pendingExternalReturn = false;
            handoffWentBackground = false;
            final WebView wv = webView;
            wv.postDelayed(new Runnable() {
                @Override
                public void run() {
                    wv.evaluateJavascript(
                            "(function(){return document.body ? "
                                    + "document.body.innerText.trim().length : 0;})()",
                            new ValueCallback<String>() {
                                @Override
                                public void onReceiveValue(String value) {
                                    long len = -1;
                                    // evaluateJavascript returns the JSON
                                    // text "null" when the page has no body
                                    // (about:blank etc.) — that IS the blank
                                    // case, so count it as 0 (audit v1.0).
                                    if ("null".equals(value)) {
                                        len = 0;
                                    } else {
                                        try {
                                            len = Long.parseLong(value);
                                        } catch (Exception ignored) {
                                        }
                                    }
                                    if (len >= 0 && len < 2) {
                                        if (wv.canGoBack()) {
                                            wv.goBack();
                                        } else {
                                            wv.reload();
                                        }
                                    }
                                }
                            });
                }
            }, 700);
        } else if (pendingExternalReturn) {
            // A resume that never went to background (e.g. the app
            // chooser was cancelled): the repair must not stay armed.
            pendingExternalReturn = false;
        }
    }
}
