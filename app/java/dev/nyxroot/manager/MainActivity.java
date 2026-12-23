// SPDX-License-Identifier: Apache-2.0
package dev.nyxroot.manager;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int COLOR_BG = 0xFFF4F6FB;
    private static final int COLOR_PRIMARY = 0xFF2563EB;
    private static final int COLOR_PRIMARY_SOFT = 0xFFDBEAFE;
    private static final int COLOR_SUCCESS = 0xFF16A34A;
    private static final int COLOR_TEXT = 0xFF0F172A;
    private static final int COLOR_MUTED = 0xFF64748B;
    private static final int COLOR_STROKE = 0xFFE2E8F0;
    private static final int COLOR_SECONDARY_TEXT = 0xFF334155;

    private static final class AppEntry {
        final String label;
        final String pkg;
        final int uid;
        final boolean system;
        final Drawable icon;

        AppEntry(String label, String pkg, int uid, boolean system, Drawable icon) {
            this.label = label;
            this.pkg = pkg;
            this.uid = uid;
            this.system = system;
            this.icon = icon;
        }
    }

    private static final class Holder {
        ImageView icon;
        TextView title;
        TextView sub;
        Switch sw;
    }

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Set<Integer> allowedUids = new HashSet<>();

    private AppAdapter adapter;
    private List<AppEntry> allApps;
    private TextView statusTitle;
    private TextView statusSub;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progress;
    private Button rootBtn;
    private Button consoleBtn;
    private Button testSuBtn;
    private Button refreshBtn;
    private EditText searchBox;
    private CheckBox showSystemBox;
    private TextView tabRoot;
    private TextView tabApps;
    private TextView appsCount;
    private View rootTabView;
    private View appsTabView;
    private int currentTab = 0;
    private File logFile;

    private boolean daemonOnline = false;
    private boolean rooting = false;
    private float savedBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;

    private final Runnable logPoller = new Runnable() {
        @Override
        public void run() {
            if (!rooting) return;
            String text = readLogTail(3200);
            logView.setText(text.isEmpty() ? "Starting exploit..." : text);
            logScroll.post(new Runnable() {
                @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
            });
            ui.postDelayed(this, 250);
        }
    };

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static Typeface sans(int weight) {
        return Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), weight, false);
    }

    private static Typeface mono(int weight) {
        return Typeface.create(Typeface.create("monospace", Typeface.NORMAL), weight, false);
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp((int) radiusDp));
        return g;
    }

    private GradientDrawable roundedStroke(int color, int strokeColor, float radiusDp) {
        GradientDrawable g = rounded(color, radiusDp);
        g.setStroke(dp(1), strokeColor);
        return g;
    }

    private Button makeSecondaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14f);
        b.setTypeface(sans(500));
        b.setLetterSpacing(0.01f);
        b.setTextColor(COLOR_SECONDARY_TEXT);
        b.setBackground(roundedStroke(Color.WHITE, COLOR_STROKE, 12));
        b.setElevation(dp(1));
        b.setPadding(dp(8), dp(12), dp(8), dp(12));
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setStateListAnimator(null);
        return b;
    }

    private void styleRootButton(boolean enabled, int bgColor, String label) {
        rootBtn.setText(label);
        rootBtn.setEnabled(enabled);
        rootBtn.setBackground(rounded(bgColor, 16));
        rootBtn.setTextColor(Color.WHITE);
        rootBtn.setElevation(dp(2));
    }

    private TextView makeOverline(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12f);
        t.setTypeface(sans(600));
        t.setTextColor(COLOR_MUTED);
        t.setLetterSpacing(0.08f);
        return t;
    }

    private View buildStatusCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setBackground(rounded(Color.WHITE, 22));
        card.setElevation(dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(12));
        card.setLayoutParams(lp);

        card.addView(makeOverline("DEVICE STATUS"));

        statusTitle = new TextView(this);
        statusTitle.setText("Checking root status...");
        statusTitle.setTextSize(24f);
        statusTitle.setTypeface(sans(700));
        statusTitle.setLetterSpacing(-0.01f);
        statusTitle.setTextColor(COLOR_TEXT);
        statusTitle.setPadding(0, dp(8), 0, 0);
        card.addView(statusTitle);

        statusSub = new TextView(this);
        statusSub.setTextSize(14f);
        statusSub.setTypeface(sans(400));
        statusSub.setTextColor(COLOR_MUTED);
        statusSub.setLineSpacing(dp(3), 1.3f);
        statusSub.setPadding(0, dp(8), 0, dp(18));
        card.addView(statusSub);

        rootBtn = new Button(this);
        rootBtn.setAllCaps(false);
        rootBtn.setTextSize(16f);
        rootBtn.setTypeface(sans(600));
        rootBtn.setLetterSpacing(0.02f);
        rootBtn.setPadding(dp(16), dp(15), dp(16), dp(15));
        rootBtn.setMinHeight(dp(56));
        rootBtn.setMinimumHeight(dp(56));
        rootBtn.setStateListAnimator(null);
        rootBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startRoot(); }
        });
        card.addView(rootBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setIndeterminateTintList(ColorStateList.valueOf(COLOR_PRIMARY));
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(5));
        prLp.setMargins(0, dp(14), 0, 0);
        card.addView(progress, prLp);
        return card;
    }

    private View buildSecondaryButtons() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, 0, 0, dp(2));
        row.setLayoutParams(rowLp);

        consoleBtn = makeSecondaryButton("Root shell");
        consoleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openRootShell(); }
        });
        testSuBtn = makeSecondaryButton("Test su");
        testSuBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runSuTest(); }
        });
        refreshBtn = makeSecondaryButton("Refresh");
        refreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!rooting) refreshAll(true);
            }
        });

        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p1.setMargins(0, 0, dp(8), 0);
        row.addView(consoleBtn, p1);
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p2.setMargins(0, 0, dp(8), 0);
        row.addView(testSuBtn, p2);
        LinearLayout.LayoutParams p3 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(refreshBtn, p3);
        return row;
    }

    private View buildLogPanel() {
        logScroll = new ScrollView(this);
        logScroll.setBackground(rounded(0xFF0B1220, 16));
        logScroll.setPadding(dp(14), dp(12), dp(14), dp(12));
        logScroll.setFillViewport(true);
        logScroll.setClipToOutline(true);
        logView = new TextView(this);
        logView.setTypeface(mono(400));
        logView.setTextSize(12f);
        logView.setLineSpacing(dp(3), 1.3f);
        logView.setTextColor(0xFFA7F3D0);
        logView.setTextIsSelectable(true);
        logView.setText("Exploit output will appear here.");
        logScroll.addView(logView);
        return logScroll;
    }

    private View buildAppsHeader() {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, dp(10));
        head.setLayoutParams(lp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("App root access");
        title.setTextSize(24f);
        title.setTypeface(sans(700));
        title.setLetterSpacing(-0.01f);
        title.setTextColor(COLOR_TEXT);
        TextView sub = new TextView(this);
        sub.setText("Choose which apps may request su. Grants reset on reboot.");
        sub.setTextSize(14f);
        sub.setTypeface(sans(400));
        sub.setTextColor(COLOR_MUTED);
        sub.setLineSpacing(dp(2), 1.2f);
        sub.setPadding(0, dp(4), 0, 0);
        col.addView(title);
        col.addView(sub);
        head.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        appsCount = new TextView(this);
        appsCount.setText("0 allowed");
        appsCount.setTextSize(12f);
        appsCount.setTypeface(sans(600));
        appsCount.setLetterSpacing(0.01f);
        appsCount.setTextColor(COLOR_PRIMARY);
        appsCount.setBackground(rounded(COLOR_PRIMARY_SOFT, 20));
        appsCount.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.setMargins(dp(10), 0, 0, 0);
        head.addView(appsCount, pillLp);
        return head;
    }

    private View buildFilterBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(4));
        row.setLayoutParams(lp);

        row.addView(makeOverline("INSTALLED APPS"), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        showSystemBox = new CheckBox(this);
        showSystemBox.setText("System apps");
        showSystemBox.setTextSize(14f);
        showSystemBox.setTypeface(sans(400));
        showSystemBox.setTextColor(COLOR_SECONDARY_TEXT);
        showSystemBox.setButtonTintList(ColorStateList.valueOf(COLOR_PRIMARY));
        showSystemBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (adapter != null) adapter.setShowSystem(isChecked);
            }
        });
        row.addView(showSystemBox);
        return row;
    }

    private EditText buildSearchBox() {
        EditText e = new EditText(this);
        e.setHint("Search apps by name, package, or UID");
        e.setSingleLine(true);
        e.setTextSize(14f);
        e.setTypeface(sans(400));
        e.setTextColor(COLOR_TEXT);
        e.setHintTextColor(COLOR_MUTED);
        e.setBackground(roundedStroke(Color.WHITE, COLOR_STROKE, 14));
        e.setPadding(dp(16), dp(13), dp(16), dp(13));
        e.setMinHeight(dp(48));
        e.setMinimumHeight(dp(48));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        e.setLayoutParams(lp);
        e.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (adapter != null) adapter.setFilter(s.toString());
            }
        });
        return e;
    }

    private TextView makeTab(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(14f);
        t.setTypeface(sans(600));
        t.setLetterSpacing(0.01f);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(12), 0, dp(12));
        t.setMinHeight(dp(48));
        t.setMinimumHeight(dp(48));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    private void styleTab(TextView tab, boolean selected) {
        if (tab == null) return;
        tab.setBackground(selected ? rounded(Color.WHITE, 12) : rounded(0x00000000, 12));
        tab.setTextColor(selected ? COLOR_PRIMARY : COLOR_MUTED);
        tab.setElevation(selected ? dp(2) : 0f);
    }

    private void selectTab(int index) {
        currentTab = index == 1 ? 1 : 0;
        if (rootTabView != null)
            rootTabView.setVisibility(currentTab == 0 ? View.VISIBLE : View.GONE);
        if (appsTabView != null)
            appsTabView.setVisibility(currentTab == 1 ? View.VISIBLE : View.GONE);
        styleTab(tabRoot, currentTab == 0);
        styleTab(tabApps, currentTab == 1);
    }

    private View buildRootTab() {
        LinearLayout tab = new LinearLayout(this);
        tab.setOrientation(LinearLayout.VERTICAL);
        tab.addView(buildStatusCard());
        tab.addView(buildSecondaryButtons());

        TextView logLabel = makeOverline("LIVE OUTPUT");
        logLabel.setPadding(0, dp(12), 0, 0);
        tab.addView(logLabel);
        tab.addView(buildLogPanel(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return tab;
    }

    private View buildAppsTab() {
        LinearLayout tab = new LinearLayout(this);
        tab.setOrientation(LinearLayout.VERTICAL);
        tab.addView(buildAppsHeader());
        searchBox = buildSearchBox();
        tab.addView(searchBox);
        tab.addView(buildFilterBar());

        ListView list = new ListView(this);
        list.setBackground(rounded(Color.WHITE, 18));
        list.setElevation(dp(2));
        list.setClipToOutline(true);
        list.setDivider(new ColorDrawable(0xFFEEF2F7));
        list.setDividerHeight(dp(1));
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        list.setSelector(new ColorDrawable(0x00000000));
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        listLp.setMargins(0, dp(6), 0, dp(2));
        list.setLayoutParams(listLp);
        adapter = new AppAdapter();
        list.setAdapter(adapter);
        tab.addView(list);
        return tab;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getActionBar() != null) getActionBar().hide();
        setTitle("NyxRoot Manager");
        getWindow().setStatusBarColor(COLOR_BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

        logFile = new File(getFilesDir(), "root.log");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setPadding(dp(16), dp(14), dp(16), dp(8));

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = new TextView(this);
        heading.setText("NyxRoot");
        heading.setTextSize(32f);
        heading.setTypeface(sans(700));
        heading.setLetterSpacing(-0.02f);
        heading.setTextColor(COLOR_TEXT);
        hero.addView(heading, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = new TextView(this);
        badge.setText("PER-BOOT");
        badge.setTextSize(12f);
        badge.setTypeface(sans(600));
        badge.setTextColor(COLOR_PRIMARY);
        badge.setLetterSpacing(0.08f);
        badge.setBackground(rounded(COLOR_PRIMARY_SOFT, 20));
        badge.setPadding(dp(10), dp(6), dp(10), dp(6));
        hero.addView(badge);
        root.addView(hero);

        TextView tagline = new TextView(this);
        tagline.setText("Realme 5 Pro  ·  RMX1971 A.20");
        tagline.setTextSize(14f);
        tagline.setTypeface(sans(400));
        tagline.setLetterSpacing(0.01f);
        tagline.setTextColor(COLOR_MUTED);
        tagline.setPadding(0, dp(2), 0, dp(16));
        root.addView(tagline);

        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(rounded(0xFFE8EEF7, 16));
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams tabBarLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabBarLp.setMargins(0, 0, 0, dp(10));
        tabBar.setLayoutParams(tabBarLp);

        tabRoot = makeTab("Root");
        tabApps = makeTab("Apps");
        tabRoot.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectTab(0); }
        });
        tabApps.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectTab(1); }
        });
        tabBar.addView(tabRoot, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabBar.addView(tabApps, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(tabBar);

        rootTabView = buildRootTab();
        appsTabView = buildAppsTab();
        root.addView(rootTabView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(appsTabView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        selectTab(0);

        setContentView(root);
        updateUiState();
        refreshAll(true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdown();
    }

    @Override
    public void onBackPressed() {
        if (rooting) {
            Toast.makeText(this, "Rooting in progress — keep this screen open", Toast.LENGTH_SHORT).show();
            return;
        }
        if (currentTab != 0) {
            selectTab(0);
            return;
        }
        super.onBackPressed();
    }

    private void refreshAll(final boolean reloadApps) {
        if (!rooting) {
            statusSub.setText("Checking root daemon and policy...");
        }
        bg.execute(new Runnable() {
            @Override public void run() {
                String res = RootBridge.nativeAllowed();
                final boolean online = res != null && res.startsWith("OK\n");
                final Set<Integer> allowed = RootBridge.parseAllowed(res);
                final List<AppEntry> apps = (reloadApps || allApps == null) ? loadApps() : allApps;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (rooting) return;
                        daemonOnline = online;
                        allApps = apps;
                        allowedUids.clear();
                        allowedUids.addAll(allowed);
                        adapter.setApps(apps);
                        adapter.setAllowed(allowedUids);
                        updateUiState();
                        if (online && !rooting && logView != null
                                && logView.getText().toString().equals("Exploit output will appear here.")) {
                            showLogTail();
                        }
                    }
                });
            }
        });
    }

    private List<AppEntry> loadApps() {
        PackageManager pm = getPackageManager();
        List<ApplicationInfo> infos = pm.getInstalledApplications(0);
        List<AppEntry> out = new ArrayList<>(infos.size());
        for (ApplicationInfo ai : infos) {
            CharSequence cs = ai.loadLabel(pm);
            String label = cs == null ? ai.packageName : cs.toString();
            Drawable icon = null;
            try { icon = ai.loadIcon(pm); } catch (Throwable ignored) {}
            boolean system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            out.add(new AppEntry(label, ai.packageName, ai.uid, system, icon));
        }
        Collections.sort(out, new Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return out;
    }

    private void updateUiState() {
        if (appsCount != null)
            appsCount.setText(allowedUids.size() + " allowed");
        if (rooting) {
            statusTitle.setText("Rooting this device...");
            statusTitle.setTextColor(COLOR_PRIMARY);
            statusSub.setText("Running KGSL exploit — keep this screen on. This can take a minute.");
            progress.setVisibility(View.VISIBLE);
            styleRootButton(false, 0xFF94A3B8, "Rooting...");
        } else if (daemonOnline) {
            statusTitle.setText("Root active for this boot");
            statusTitle.setTextColor(COLOR_SUCCESS);
            statusSub.setText("SELinux permissive  ·  " + allowedUids.size() + " app(s) allowed");
            progress.setVisibility(View.GONE);
            styleRootButton(false, COLOR_SUCCESS, "Root active — resets on reboot");
        } else {
            statusTitle.setText("Not rooted");
            statusTitle.setTextColor(COLOR_TEXT);
            statusSub.setText("Tap below to gain temporary root for this boot.");
            progress.setVisibility(View.GONE);
            styleRootButton(true, COLOR_PRIMARY, "Root this device");
        }

        boolean ready = daemonOnline && !rooting;
        consoleBtn.setEnabled(ready);
        consoleBtn.setAlpha(ready ? 1f : 0.45f);
        testSuBtn.setEnabled(ready);
        testSuBtn.setAlpha(ready ? 1f : 0.45f);
        refreshBtn.setEnabled(!rooting);
        refreshBtn.setAlpha(rooting ? 0.45f : 1f);
        if (adapter != null) {
            adapter.setInteractive(ready);
            adapter.setAllowed(allowedUids);
        }
    }

    private void startRoot() {
        if (rooting || daemonOnline) return;
        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        int cap = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
        if (cap >= 0 && cap < 20) {
            new AlertDialog.Builder(this)
                    .setTitle("Battery low (" + cap + "%)")
                    .setMessage("Rooting temporarily allocates several GB and can reboot a low battery. Charge first, or continue anyway.")
                    .setPositiveButton("Continue", (d, w) -> startRootConfirmed())
                    .setNegativeButton("Cancel", null)
                    .show();
        } else {
            startRootConfirmed();
        }
    }

    private void startRootConfirmed() {
        if (rooting || daemonOnline) return;
        rooting = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams wlp = getWindow().getAttributes();
        savedBrightness = wlp.screenBrightness;
        wlp.screenBrightness = 0.01f;   /* reduce display draw on weak batteries */
        getWindow().setAttributes(wlp);
        if (logFile != null && logFile.exists()) logFile.delete();
        logView.setText("Starting exploit...");
        logScroll.setVisibility(View.VISIBLE);
        updateUiState();
        ui.post(logPoller);

        bg.execute(new Runnable() {
            @Override public void run() {
                int rc = -1;
                String err = null;
                try {
                    appendLog("[Java] staging daemon assets\n");
                    installDaemonFiles();
                    rc = RootBridge.nativeRunExploit(logFile.getAbsolutePath(), 200,
                            daemonDir().getAbsolutePath());
                    appendLog("\n[Java] native exploit returned " + rc + "\n");
                    if (rc == 0) {
                        boolean up = false;
                        for (int i = 0; i < 50; i++) {
                            if (RootBridge.nativePing()) { up = true; break; }
                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                        }
                        if (!up) err = "rootd did not start listening";
                    } else if (rc != 0) {
                        err = "Capture missed or exploit failed — tap Root this device to retry";
                        appendLog("[Java] exploit did not root\n");
                    }
                } catch (Throwable t) {
                    err = t.toString();
                    appendLog("[Java] exception: " + err + "\n");
                }
                final boolean success = (err == null && rc == 0);
                final String ferr = err;
                ui.post(new Runnable() {
                    @Override public void run() { finishRoot(success, ferr); }
                });
            }
        });
    }

    private void finishRoot(boolean success, String err) {
        rooting = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams wlp = getWindow().getAttributes();
        wlp.screenBrightness = savedBrightness;
        getWindow().setAttributes(wlp);
        progress.setVisibility(View.GONE);
        showLogTail();
        if (!success && err != null) {
            logView.append("\n" + err + "\n");
            Toast.makeText(this, err, Toast.LENGTH_LONG).show();
        }
        if (success) {
            Toast.makeText(this, "Root active for this boot", Toast.LENGTH_SHORT).show();
        }
        refreshAll(false);
        updateUiState();
    }

    private void showLogTail() {
        if (logFile == null || !logFile.exists()) return;
        String tail = readLogTail(4200);
        if (tail.isEmpty()) return;
        logView.setText(tail);
        logScroll.postDelayed(new Runnable() {
            @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
        }, 150);
    }

    private void appendLog(String text) {
        if (logFile == null) return;
        try (FileOutputStream out = new FileOutputStream(logFile, true)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException ignored) {
        }
    }

    private void copyAsset(String asset, String destPath) throws IOException {
        File dest = new File(destPath);
        File tmp = new File(destPath + ".tmp");
        if (tmp.exists()) tmp.delete();
        int total = 0;
        try (InputStream in = getAssets().open(asset);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.getFD().sync();
        }
        if (total <= 0) {
            tmp.delete();
            throw new IOException("empty asset: " + asset);
        }
        tmp.setReadable(true, false);
        tmp.setExecutable(true, false);
        if (!tmp.renameTo(dest)) {
            dest.delete();
            if (!tmp.renameTo(dest)) {
                tmp.delete();
                throw new IOException("cannot replace " + destPath);
            }
        }
    }

    private File daemonDir() throws IOException {
        File d = new File(getFilesDir(), "daemon");
        if (!d.exists() && !d.mkdirs()) throw new IOException("cannot create daemon dir");
        return d;
    }

    private void installDaemonFiles() throws IOException {
        File d = daemonDir();
        copyAsset("rootd", new File(d, "rootd").getAbsolutePath());
        copyAsset("su", new File(d, "su").getAbsolutePath());
    }

    private String readLogTail(int maxChars) {
        if (logFile == null || !logFile.exists()) return "";
        try (FileInputStream in = new FileInputStream(logFile)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            String s = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            if (s.length() > maxChars) s = s.substring(s.length() - maxChars);
            return s;
        } catch (IOException e) {
            return "";
        }
    }

    private String formatExec(String res) {
        if (res == null) return "No response";
        int nl = res.indexOf('\n');
        String status = nl < 0 ? res : res.substring(0, nl);
        String out = nl < 0 ? "" : res.substring(nl + 1);
        return "[exit " + status + "]\n" + out;
    }

    private void openRootShell() {
        if (!daemonOnline) {
            Toast.makeText(this, "Root this device first", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(4));

        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setTextSize(14f);
        input.setTypeface(sans(400));
        input.setText("id; getenforce; uname -a");
        input.setSelection(input.getText().length());
        box.addView(input);

        final Button run = new Button(this);
        run.setText("Run as root");
        run.setAllCaps(false);
        box.addView(run);

        final TextView out = new TextView(this);
        out.setTypeface(mono(400));
        out.setTextSize(13f);
        out.setLineSpacing(dp(3), 1.3f);
        out.setTextIsSelectable(true);
        out.setText("Ready.");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(out);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(280));
        slp.setMargins(0, dp(8), 0, 0);
        box.addView(scroll, slp);

        new AlertDialog.Builder(this)
                .setTitle("Root shell")
                .setView(box)
                .setNegativeButton("Close", null)
                .show();

        run.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                final String command = input.getText().toString().trim();
                if (command.isEmpty()) return;
                out.setText("$ " + command + "\n...");
                bg.execute(new Runnable() {
                    @Override public void run() {
                        final String res = RootBridge.nativeExec(command);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                out.setText("$ " + command + "\n" + formatExec(res));
                            }
                        });
                    }
                });
            }
        });
    }

    private void runSuTest() {
        if (!daemonOnline) {
            Toast.makeText(this, "Root this device first", Toast.LENGTH_SHORT).show();
            return;
        }
        final TextView out = new TextView(this);
        out.setTypeface(mono(400));
        out.setTextSize(13f);
        out.setLineSpacing(dp(3), 1.3f);
        out.setTextIsSelectable(true);
        out.setPadding(dp(18), dp(12), dp(18), dp(4));
        out.setText("Running /system/xbin/su ...");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(out);
        new AlertDialog.Builder(this)
                .setTitle("Test su")
                .setView(scroll)
                .setPositiveButton("OK", null)
                .show();

        bg.execute(new Runnable() {
            @Override public void run() {
                StringBuilder sb = new StringBuilder();
                int status = 255;
                try {
                    Process p = new ProcessBuilder("/system/xbin/su", "-c", "id; getenforce")
                            .redirectErrorStream(true).start();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line).append('\n');
                    }
                    status = p.waitFor();
                } catch (Throwable t) {
                    sb.append(t.toString()).append('\n');
                }
                final String text = "$ /system/xbin/su -c \"id; getenforce\"\n[exit "
                        + status + "]\n" + sb;
                ui.post(new Runnable() {
                    @Override public void run() { out.setText(text); }
                });
            }
        });
    }

    private void setPolicy(final AppEntry e, final boolean allow) {
        if (!rootdReady()) {
            adapter.setAllowed(allowedUids);
            return;
        }
        bg.execute(new Runnable() {
            @Override public void run() {
                final boolean ok = RootBridge.nativeToggle(e.uid, e.pkg, allow);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (ok) {
                            if (allow) allowedUids.add(e.uid); else allowedUids.remove(e.uid);
                        } else {
                            Toast.makeText(MainActivity.this,
                                    "Policy update failed", Toast.LENGTH_SHORT).show();
                        }
                        updateUiState();
                    }
                });
            }
        });
    }

    private boolean rootdReady() {
        return daemonOnline && !rooting;
    }

    private final class AppAdapter extends BaseAdapter {
        private final List<AppEntry> all = new ArrayList<>();
        private final List<AppEntry> shown = new ArrayList<>();
        private final Set<Integer> allowed = new HashSet<>();
        private String filter = "";
        private boolean showSystem = false;
        private boolean interactive = false;

        void setApps(List<AppEntry> apps) {
            all.clear();
            all.addAll(apps);
            applyFilter();
            notifyDataSetChanged();
        }

        void setAllowed(Set<Integer> allowedNow) {
            allowed.clear();
            allowed.addAll(allowedNow);
            notifyDataSetChanged();
        }

        void setInteractive(boolean value) {
            interactive = value;
            notifyDataSetChanged();
        }

        void setFilter(String q) {
            filter = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
            applyFilter();
            notifyDataSetChanged();
        }

        void setShowSystem(boolean value) {
            showSystem = value;
            applyFilter();
            notifyDataSetChanged();
        }

        private void applyFilter() {
            shown.clear();
            for (AppEntry e : all) {
                if (!showSystem && e.system) continue;
                if (!filter.isEmpty()
                        && !e.label.toLowerCase(Locale.ROOT).contains(filter)
                        && !e.pkg.toLowerCase(Locale.ROOT).contains(filter)
                        && !String.valueOf(e.uid).contains(filter)) {
                    continue;
                }
                shown.add(e);
            }
        }

        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return shown.get(position).uid; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            Holder h;
            if (convertView == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(12), dp(12), dp(12));

                h = new Holder();
                h.icon = new ImageView(MainActivity.this);
                h.icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                h.icon.setBackground(rounded(0xFFF1F5F9, 12));
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(44), dp(44));
                ilp.setMargins(0, 0, dp(12), 0);
                row.addView(h.icon, ilp);

                LinearLayout textCol = new LinearLayout(MainActivity.this);
                textCol.setOrientation(LinearLayout.VERTICAL);
                h.title = new TextView(MainActivity.this);
                h.title.setTextSize(16f);
                h.title.setTextColor(COLOR_TEXT);
                h.title.setTypeface(sans(600));
                h.sub = new TextView(MainActivity.this);
                h.sub.setTextSize(12f);
                h.sub.setTypeface(sans(400));
                h.sub.setTextColor(COLOR_MUTED);
                h.sub.setLineSpacing(dp(2), 1.2f);
                h.sub.setPadding(0, dp(2), 0, 0);
                textCol.addView(h.title);
                textCol.addView(h.sub);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                row.addView(textCol, tlp);

                h.sw = new Switch(MainActivity.this);
                h.sw.setShowText(false);
                int[][] swStates = new int[][]{
                        {android.R.attr.state_checked}, {}};
                h.sw.setThumbTintList(new ColorStateList(swStates,
                        new int[]{COLOR_PRIMARY, 0xFFCBD5E1}));
                h.sw.setTrackTintList(new ColorStateList(swStates,
                        new int[]{0xFF93C5FD, 0xFFE2E8F0}));
                row.addView(h.sw);
                row.setTag(h);
            } else {
                row = (LinearLayout) convertView;
                h = (Holder) row.getTag();
            }

            final AppEntry e = shown.get(position);
            h.title.setText(e.label);
            h.sub.setText(e.pkg + "  ·  UID " + e.uid);
            h.icon.setImageDrawable(e.icon);
            h.sw.setOnCheckedChangeListener(null);
            h.sw.setChecked(allowed.contains(e.uid));
            h.sw.setEnabled(interactive);
            h.sw.setAlpha(interactive ? 1f : 0.4f);
            h.sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    if (interactive) setPolicy(e, isChecked);
                }
            });
            return row;
        }
    }
}
