// SPDX-License-Identifier: Apache-2.0
package dev.nyxroot.manager;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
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
    private static final class AppEntry {
        final String label;
        final String pkg;
        final int uid;

        AppEntry(String label, String pkg, int uid) {
            this.label = label;
            this.pkg = pkg;
            this.uid = uid;
        }
    }

    private static final class Holder {
        TextView title;
        TextView sub;
        Switch sw;
    }

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Set<Integer> allowedUids = new HashSet<>();

    private AppAdapter adapter;
    private List<AppEntry> appEntries;
    private TextView statusView;
    private TextView consoleOut;
    private EditText searchBox;
    private EditText cmdBox;
    private boolean rootdOnline = false;

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("NyxRoot Manager");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView heading = new TextView(this);
        heading.setText("NyxRoot");
        heading.setTextSize(22);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(heading);

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setText("rootd: checking...");
        root.addView(statusView);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        Button refreshBtn = new Button(this);
        refreshBtn.setText("Refresh");
        refreshBtn.setOnClickListener(v -> refresh(true));
        Button infoBtn = new Button(this);
        infoBtn.setText("Root info");
        infoBtn.setOnClickListener(v -> {
            cmdBox.setText("id; getenforce; uname -a");
            runCommand();
        });
        buttons.addView(refreshBtn);
        buttons.addView(infoBtn);
        Button suBtn = new Button(this);
        suBtn.setText("Test su");
        suBtn.setOnClickListener(v -> runSuTest());
        buttons.addView(suBtn);
        root.addView(buttons);

        searchBox = new EditText(this);
        searchBox.setHint("Filter apps by name, package, or uid");
        searchBox.setSingleLine(true);
        searchBox.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (adapter != null) adapter.setFilter(s.toString());
            }
        });
        root.addView(searchBox);

        LinearLayout consoleBox = new LinearLayout(this);
        consoleBox.setOrientation(LinearLayout.VERTICAL);
        consoleBox.setPadding(0, dp(4), 0, dp(4));

        TextView consoleLabel = new TextView(this);
        consoleLabel.setText("Root console");
        consoleLabel.setTypeface(Typeface.DEFAULT_BOLD);
        consoleBox.addView(consoleLabel);

        LinearLayout cmdRow = new LinearLayout(this);
        cmdRow.setOrientation(LinearLayout.HORIZONTAL);
        cmdBox = new EditText(this);
        cmdBox.setHint("id; getenforce");
        cmdBox.setText("id; getenforce");
        cmdBox.setSingleLine(true);
        LinearLayout.LayoutParams cmdLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cmdRow.addView(cmdBox, cmdLp);
        Button runBtn = new Button(this);
        runBtn.setText("Run");
        runBtn.setOnClickListener(v -> runCommand());
        cmdRow.addView(runBtn);
        consoleBox.addView(cmdRow);

        ScrollView consoleScroll = new ScrollView(this);
        consoleScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));
        consoleOut = new TextView(this);
        consoleOut.setTextSize(12);
        consoleOut.setTypeface(Typeface.MONOSPACE);
        consoleOut.setTextIsSelectable(true);
        consoleOut.setText("Ready.");
        consoleScroll.addView(consoleOut);
        consoleBox.addView(consoleScroll);
        root.addView(consoleBox);

        TextView appsLabel = new TextView(this);
        appsLabel.setText("Applications (toggle ON to allow su)");
        appsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(appsLabel);

        ListView list = new ListView(this);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        list.setLayoutParams(listLp);
        adapter = new AppAdapter();
        list.setAdapter(adapter);
        root.addView(list);

        setContentView(root);
        refresh(true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdownNow();
    }

    private List<AppEntry> loadApps() {
        PackageManager pm = getPackageManager();
        List<ApplicationInfo> infos = pm.getInstalledApplications(0);
        List<AppEntry> out = new ArrayList<>(infos.size());
        for (ApplicationInfo ai : infos) {
            CharSequence cs = ai.loadLabel(pm);
            String label = cs == null ? ai.packageName : cs.toString();
            out.add(new AppEntry(label, ai.packageName, ai.uid));
        }
        Collections.sort(out, new Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return out;
    }

    private void refresh(final boolean reloadApps) {
        statusView.setText("rootd: checking...");
        bg.execute(() -> {
            String res = RootBridge.nativeAllowed();
            final boolean online = res != null && res.startsWith("OK\n");
            final Set<Integer> allowed = RootBridge.parseAllowed(res);
            final List<AppEntry> apps = (reloadApps || appEntries == null)
                    ? loadApps() : appEntries;
            ui.post(() -> {
                rootdOnline = online;
                appEntries = apps;
                allowedUids.clear();
                allowedUids.addAll(allowed);
                adapter.setApps(apps);
                adapter.setAllowed(allowedUids);
                adapter.setFilter(searchBox.getText().toString());
                updateStatus();
            });
        });
    }

    private void updateStatus() {
        if (rootdOnline) {
            statusView.setText("rootd: online  ·  " + allowedUids.size()
                    + " UID(s) allowed  ·  grants last until reboot");
        } else {
            statusView.setText("rootd: offline — run /data/local/tmp/nyxroot via adb first");
        }
    }

    private void setPolicy(final AppEntry e, final boolean allow) {
        if (!rootdOnline) {
            Toast.makeText(this, "rootd is offline", Toast.LENGTH_SHORT).show();
            adapter.setAllowed(allowedUids);
            return;
        }
        bg.execute(() -> {
            final boolean ok = RootBridge.nativeToggle(e.uid, e.pkg, allow);
            ui.post(() -> {
                if (ok) {
                    if (allow) allowedUids.add(e.uid); else allowedUids.remove(e.uid);
                    adapter.setAllowed(allowedUids);
                    updateStatus();
                } else {
                    Toast.makeText(this, "Policy update failed", Toast.LENGTH_SHORT).show();
                    adapter.setAllowed(allowedUids);
                    updateStatus();
                }
            });
        });
    }

    private void runSuTest() {
        consoleOut.setText("$ su -c \"id; getenforce\"\n...");
        bg.execute(() -> {
            StringBuilder sb = new StringBuilder();
            int status = 255;
            try {
                Process p = new ProcessBuilder("/system/xbin/su", "-c", "id; getenforce")
                        .redirectErrorStream(true).start();
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
                status = p.waitFor();
            } catch (Exception ex) {
                sb.append(ex.toString()).append('\n');
            }
            final String out = sb.toString();
            final int st = status;
            ui.post(() -> consoleOut.setText(
                    "$ /system/xbin/su -c \"id; getenforce\"\n[exit " + st + "]\n" + out));
        });
    }

    private void runCommand() {
        final String command = cmdBox.getText().toString().trim();
        if (command.isEmpty()) return;
        consoleOut.setText("$ " + command + "\n...");
        bg.execute(() -> {
            final String res = RootBridge.nativeExec(command);
            ui.post(() -> {
                if (res == null) {
                    consoleOut.setText("$ " + command + "\nnull response");
                    return;
                }
                int nl = res.indexOf('\n');
                String status = nl < 0 ? res : res.substring(0, nl);
                String out = nl < 0 ? "" : res.substring(nl + 1);
                consoleOut.setText("$ " + command + "\n[exit " + status + "]\n" + out);
            });
        });
    }

    private final class AppAdapter extends BaseAdapter {
        private final List<AppEntry> all = new ArrayList<>();
        private final List<AppEntry> shown = new ArrayList<>();
        private final Set<Integer> allowed = new HashSet<>();
        private String filter = "";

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

        void setFilter(String q) {
            filter = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
            applyFilter();
            notifyDataSetChanged();
        }

        private void applyFilter() {
            shown.clear();
            if (filter.isEmpty()) {
                shown.addAll(all);
                return;
            }
            for (AppEntry e : all) {
                if (e.label.toLowerCase(Locale.ROOT).contains(filter)
                        || e.pkg.toLowerCase(Locale.ROOT).contains(filter)
                        || String.valueOf(e.uid).contains(filter)) {
                    shown.add(e);
                }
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
                row.setPadding(dp(4), dp(8), dp(4), dp(8));

                LinearLayout textCol = new LinearLayout(MainActivity.this);
                textCol.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                h = new Holder();
                h.title = new TextView(MainActivity.this);
                h.title.setTextSize(16);
                h.title.setTextColor(Color.BLACK);
                h.sub = new TextView(MainActivity.this);
                h.sub.setTextSize(12);
                h.sub.setTextColor(0xFF666666);
                textCol.addView(h.title);
                textCol.addView(h.sub);
                h.sw = new Switch(MainActivity.this);
                row.addView(textCol, textLp);
                row.addView(h.sw);
                row.setTag(h);
            } else {
                row = (LinearLayout) convertView;
                h = (Holder) row.getTag();
            }

            final AppEntry e = shown.get(position);
            h.title.setText(e.label);
            h.sub.setText(e.pkg + "  ·  uid " + e.uid);
            h.sw.setOnCheckedChangeListener(null);
            h.sw.setChecked(allowed.contains(e.uid));
            h.sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    setPolicy(e, isChecked);
                }
            });
            return row;
        }
    }
}
