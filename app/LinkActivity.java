package jp.kinako.houseplus;

import android.app.Activity;
import android.content.Intent;
import android.content.MutableContextWrapper;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.util.Properties;

/**
 * House-plus link screen (viewer). The browser itself lives in
 * PollService's BrowserCore (in this same :link process); this activity
 * only borrows its WebView to show it, and carries the link-wait
 * ON/OFF toggle. A house-style bottom bar (tabs + link + reload) is
 * attached so the user can move between the muse.ai tabs and this
 * screen.
 *
 * The service normally starts by itself whenever any house screen
 * opens (see PollService.ensureStarted); this screen's toggle is the
 * master switch for that. Also the entry point for the "wake" App Link
 * (https://YOUR_DOMAIN/wake), kept as a spare way to
 * restart waiting if the service was killed in the background: arriving
 * from that link turns link-wait ON.
 */
public class LinkActivity extends Activity {
    private TextView status;
    private Button residentButton;
    private LinearLayout webHolder;
    private WebView borrowed;
    private Button[] tabButtons = new Button[3];
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean destroyed = false;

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

        // Same rule as the tabs, for this :link process: the WebView data
        // suffix must be set before the first WebView exists here. The
        // service sets it too; whichever runs first wins, both use "link".
        try {
            WebView.setDataDirectorySuffix("link");
        } catch (IllegalStateException ignored) {
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        status = new TextView(this);
        status.setTextSize(12);
        status.setPadding(16, 10, 8, 10);
        status.setText("リンク： 起動中…");
        bar.addView(status, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        residentButton = new Button(this);
        residentButton.setTextSize(12);
        residentButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean next = !PollService.isEnabled(LinkActivity.this);
                PollService.setEnabled(LinkActivity.this, next);
                refreshBar();
            }
        });
        bar.addView(residentButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        webHolder = new LinearLayout(this);
        root.addView(webHolder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom bar, same look as the house tab bar: the three muse.ai
        // tabs, this link screen (highlighted), and reload.
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(Color.parseColor("#F3E9D7"));
        tabBar.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 1; i <= 3; i++) {
            final int target = i;
            Button b = new Button(this);
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
            b.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { switchTab(target); }
            });
            tabButtons[i - 1] = b;
            tabBar.addView(b);
        }
        Button link = new Button(this);
        link.setFocusable(false);
        link.setFocusableInTouchMode(false);
        link.setText("● リンク");
        link.setTypeface(null, Typeface.BOLD);
        link.setTextColor(Color.parseColor("#5B4636"));
        link.setBackgroundColor(Color.parseColor("#E7CD9F"));
        link.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        tabBar.addView(link);
        Button reload = new Button(this);
        reload.setFocusable(false);
        reload.setFocusableInTouchMode(false);
        reload.setText("再読込");
        reload.setTextColor(Color.parseColor("#5B4636"));
        reload.setBackgroundColor(Color.TRANSPARENT);
        reload.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f));
        reload.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (borrowed != null) borrowed.reload(); }
        });
        tabBar.addView(reload);
        root.addView(tabBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        handleWakeIntent(getIntent());
        refreshBar();
        refreshTabLabels();

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        PollService.ensureStarted(this);

        attachWhenReady();
        ui.postDelayed(new Runnable() {
            @Override public void run() { tickStatus(); }
        }, 1000);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWakeIntent(intent);
        refreshBar();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshTabLabels();
    }

    /**
     * Launched from the "wake" link (the spare restart path): turn
     * link-wait ON, which also starts the service.
     */
    private void handleWakeIntent(Intent intent) {
        if (intent == null) return;
        if (!Intent.ACTION_VIEW.equals(intent.getAction())) return;
        android.net.Uri data = intent.getData();
        if (data == null) return;
        if ("/wake".equals(data.getPath())) {
            PollService.setEnabled(this, true);
        }
    }

    private void refreshBar() {
        boolean on = PollService.isEnabled(this);
        residentButton.setText(on ? "リンク待機 ON" : "リンク待機 OFF");
    }

    // Tab names live in the same shared file the tab processes use
    // (tabnames.properties in the app's files dir), so renames done on a
    // tab show up here too.
    private String tabName(int i) {
        Properties p = new Properties();
        File f = new File(getFilesDir(), "tabnames.properties");
        if (f.exists()) {
            try {
                FileInputStream in = new FileInputStream(f);
                p.load(in);
                in.close();
            } catch (Exception ignored) {
            }
        }
        String name = p.getProperty("tab" + i);
        if (name == null || name.trim().isEmpty()) {
            return "タブ" + i;
        }
        return name;
    }

    private void refreshTabLabels() {
        for (int i = 1; i <= 3; i++) {
            Button b = tabButtons[i - 1];
            if (b == null) continue;
            b.setText(tabName(i));
            b.setTypeface(null, Typeface.NORMAL);
            b.setTextColor(Color.parseColor("#5B4636"));
            b.setBackgroundColor(Color.TRANSPARENT);
        }
    }

    private void switchTab(int target) {
        Intent intent = new Intent(this, classForTab(target));
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
    }

    private void tickStatus() {
        if (destroyed) return;
        if (!PollService.isEnabled(this)) {
            status.setText("リンク： 待機はOFFです（ボタンでONにできます）");
        } else {
            BrowserCore c = PollService.core;
            if (c != null) status.setText("リンク： " + c.getStatus());
        }
        ui.postDelayed(new Runnable() {
            @Override public void run() { tickStatus(); }
        }, 1000);
    }

    private void attachWhenReady() {
        final BrowserCore c = PollService.core;
        if (c == null) {
            ui.postDelayed(new Runnable() {
                @Override public void run() { if (!destroyed) attachWhenReady(); }
            }, 300);
            return;
        }
        borrowed = c.getWebView();
        ViewGroup parent = (ViewGroup) borrowed.getParent();
        if (parent != null) parent.removeView(borrowed);
        if (borrowed.getContext() instanceof MutableContextWrapper) {
            ((MutableContextWrapper) borrowed.getContext()).setBaseContext(this);
        }
        webHolder.addView(borrowed, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        borrowed.post(new Runnable() {
            @Override public void run() {
                if (borrowed != null) c.onAttached(borrowed.getWidth(), borrowed.getHeight());
            }
        });
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (borrowed != null) {
            ViewGroup parent = (ViewGroup) borrowed.getParent();
            if (parent != null) parent.removeView(borrowed);
            if (borrowed.getContext() instanceof MutableContextWrapper) {
                ((MutableContextWrapper) borrowed.getContext())
                        .setBaseContext(getApplicationContext());
            }
            borrowed = null;
        }
        // The service's lifetime is governed by the link-wait toggle
        // alone (PollService.setEnabled); leaving this screen no longer
        // stops it.
        super.onDestroy();
    }
}
