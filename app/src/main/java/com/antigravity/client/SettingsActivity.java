package com.antigravity.client;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import com.google.android.material.button.MaterialButton;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v35 Control Center: live supervisor health, webdesk/SSH quick actions,
 * proxy editor + connectivity probe, engine toggles, update checker, and
 * full diagnostic log export — accessible anytime from the foreground
 * notification or splash screen without restarting the Hub UI.
 */
public class SettingsActivity extends AppCompatActivity {

    private static final String REPO = "bogdanmikka8-max/antigravity-for-android";
    private static final String RELEASES_URL = "https://github.com/" + REPO + "/releases";
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/" + REPO + "/releases/latest";

    private TextView versionView;
    private TextView verdictView;
    private TextView diagSummary;
    private TextView webdeskInfo;
    private SwitchCompat switchChatBackup;
    private TextView chatBackupStatus;
    private SwitchCompat switchRamSaver;
    private SwitchCompat switchHostMode;
    private SwitchCompat switchSmartWakeLock;
    private SwitchCompat switchAgentNotify;
    private SwitchCompat switchRegion;
    private TextView regionStatus;
    private SwitchCompat switchUnlock;
    private TextView unlockStatus;
    private SwitchCompat switchAutoTunnel;
    private SwitchCompat switchWeakWifi;
    private TextView autoTunnelStatus;
    private android.widget.EditText proxyInput;
    private SwitchCompat switchScratch;
    private TextView scratchStatus;
    private SwitchCompat switchBoot;
    private TextView batteryStatus;
    private MaterialButton batteryBtn;
    private TextView storageSummary;
    private TextView updateStatus;
    private MaterialButton installUpdateBtn;

    private int appVersionCode = 0;
    private String appVersionName = "";
    private volatile String latestReleaseUrl = RELEASES_URL;
    private volatile String latestApkUrl = null;
    private volatile String latestShaUrl = null;
    private androidx.activity.result.ActivityResultLauncher<String[]> zipImportPicker;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        readAppVersion();

        versionView = findViewById(R.id.settings_version);
        verdictView = findViewById(R.id.diag_verdict);
        diagSummary = findViewById(R.id.diag_summary);
        webdeskInfo = findViewById(R.id.webdesk_info);
        switchChatBackup = findViewById(R.id.settings_switch_chat_backup);
        chatBackupStatus = findViewById(R.id.settings_chat_backup_status);
        switchRamSaver = findViewById(R.id.settings_switch_ram_saver);
        switchHostMode = findViewById(R.id.settings_switch_host_mode);
        switchSmartWakeLock = findViewById(R.id.settings_switch_smart_wakelock);
        switchAgentNotify = findViewById(R.id.settings_switch_agent_notify);
        switchRegion = findViewById(R.id.settings_switch_region);
        regionStatus = findViewById(R.id.settings_region_status);
        switchUnlock = findViewById(R.id.settings_switch_unlock);
        unlockStatus = findViewById(R.id.settings_unlock_status);
        switchAutoTunnel = findViewById(R.id.settings_switch_autotunnel);
        switchWeakWifi = findViewById(R.id.settings_switch_weak_wifi);
        autoTunnelStatus = findViewById(R.id.settings_autotunnel_status);
        proxyInput = findViewById(R.id.settings_proxy_input);
        switchScratch = findViewById(R.id.settings_switch_scratch);
        scratchStatus = findViewById(R.id.settings_scratch_status);
        switchBoot = findViewById(R.id.settings_switch_boot);
        batteryStatus = findViewById(R.id.settings_battery_status);
        batteryBtn = findViewById(R.id.btn_battery_opt);
        storageSummary = findViewById(R.id.storage_summary);
        updateStatus = findViewById(R.id.update_status);
        installUpdateBtn = findViewById(R.id.btn_install_update);

        versionView.setText("v" + (appVersionName.isEmpty() ? "1.0" : appVersionName));

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_refresh).setOnClickListener(v -> refreshAll());

        findViewById(R.id.btn_restart_core).setOnClickListener(v -> {
            Toast.makeText(this, "Перезапускаю движок…", Toast.LENGTH_SHORT).show();
            CoreService.requestRestart(this);
            diagSummary.postDelayed(this::refreshAll, 2500);
        });
        findViewById(R.id.btn_share_diag).setOnClickListener(v -> shareFullDiagnostics());

        findViewById(R.id.btn_open_webdesk).setOnClickListener(v -> openWebdesk());
        findViewById(R.id.btn_copy_webdesk).setOnClickListener(v -> copyWebdeskUrl());

        findViewById(R.id.btn_backup_chats_now).setOnClickListener(v -> backupChatsNow());
        findViewById(R.id.btn_restore_chats_now).setOnClickListener(v -> restoreChatsNow());
        findViewById(R.id.btn_export_chats_zip).setOnClickListener(v -> exportChatsZipNow());
        zipImportPicker = registerForActivityResult(
                new androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
                uri -> { if (uri != null) importChatsZipFromUri(uri); });
        findViewById(R.id.btn_import_chats_zip).setOnClickListener(v ->
                zipImportPicker.launch(new String[]{"application/zip", "application/octet-stream", "*/*"}));

        findViewById(R.id.btn_rotate_tunnel).setOnClickListener(v -> rotateTunnelNow());
        findViewById(R.id.btn_test_google).setOnClickListener(v -> testGoogleConnectivity());
        findViewById(R.id.btn_pick_node).setOnClickListener(v -> openNodePicker());
        findViewById(R.id.btn_save_proxy).setOnClickListener(v -> saveCustomProxy());
        String savedCustom = !ProxySettings.get(this).isEmpty()
                ? ProxySettings.get(this) : AutoTunnelSettings.getRelayUrl(this);
        proxyInput.setText(savedCustom);

        setupSwitches();
        setupCollapsible(R.id.header_section_power, R.id.content_section_power, "ПАМЯТЬ И БАТАРЕЯ");
        setupCollapsible(R.id.header_section_terminal, R.id.content_section_terminal, "ТЕРМИНАЛ И ОЧИСТКА");
        setupCollapsible(R.id.header_section_compat, R.id.content_section_compat, "СОВМЕСТИМОСТЬ АККАУНТА");
        batteryBtn.setOnClickListener(v -> requestBatteryExemption());

        findViewById(R.id.btn_clean_cache).setOnClickListener(v -> cleanCaches());

        MaterialButton checkBtn = findViewById(R.id.btn_check_update);
        checkBtn.setOnClickListener(v -> checkUpdates());
        findViewById(R.id.btn_open_releases).setOnClickListener(v -> openUrl(latestReleaseUrl));
        installUpdateBtn.setOnClickListener(v -> downloadAndInstallUpdate());
        findViewById(R.id.btn_install_from_downloads).setOnClickListener(v -> installFromDownloads());
        findViewById(R.id.btn_open_telegram).setOnClickListener(v -> openUrl("https://t.me/agdroid"));

        refreshAll();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    @SuppressWarnings("deprecation")
    private void readAppVersion() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            appVersionName = pi.versionName == null ? "" : pi.versionName;
            appVersionCode = Build.VERSION.SDK_INT >= 28
                    ? (int) pi.getLongVersionCode()
                    : pi.versionCode;
        } catch (Exception ignore) {}
    }

    private void setupSwitches() {
        switchChatBackup.setChecked(ChatPersistence.isEnabled(this));
        switchChatBackup.setOnCheckedChangeListener((btn, checked) -> {
            ChatPersistence.setEnabled(this, checked);
            if (checked && !ScratchRedirect.hasAccess(this)) {
                requestAllFilesAccess();
            } else if (checked) {
                ChatPersistence.startPeriodicBackup(this);
                ChatPersistence.backupAsync(this);
            } else {
                ChatPersistence.stopPeriodicBackup();
            }
            refreshChatBackupStatus();
        });

        switchRamSaver.setChecked(UiPrefs.isRamSaver(this));
        switchRamSaver.setOnCheckedChangeListener((btn, checked) -> {
            UiPrefs.setRamSaver(this, checked);
            Toast.makeText(this,
                    checked ? "Экономия ОЗУ в фоне включена"
                            : "Экономия ОЗУ в фоне выключена",
                    Toast.LENGTH_SHORT).show();
        });

        switchHostMode.setChecked(UiPrefs.isHostMode(this));
        switchHostMode.setOnCheckedChangeListener((btn, checked) -> {
            UiPrefs.setHostMode(this, checked);
            Toast.makeText(this,
                    checked ? "Фоновый режим (Host Mode) включён — WebView будет выгружен"
                            : "Полный интерфейс включён",
                    Toast.LENGTH_SHORT).show();
        });

        switchSmartWakeLock.setChecked(UiPrefs.isSmartWakeLock(this));
        switchSmartWakeLock.setOnCheckedChangeListener((btn, checked) -> {
            UiPrefs.setSmartWakeLock(this, checked);
            CoreService.refreshWakeLockMode();
            Toast.makeText(this,
                    checked ? "Умный WakeLock включён (экономия батареи)"
                            : "Постоянный WakeLock включён",
                    Toast.LENGTH_SHORT).show();
        });

        switchAgentNotify.setChecked(UiPrefs.isAgentNotify(this));
        switchAgentNotify.setOnCheckedChangeListener((btn, checked) -> {
            UiPrefs.setAgentNotify(this, checked);
            Toast.makeText(this,
                    checked ? "Уведомления о задачах включены"
                            : "Уведомления о задачах выключены",
                    Toast.LENGTH_SHORT).show();
        });

        switchRegion.setChecked(RegionPatch.isEnabled(this));
        switchRegion.setOnCheckedChangeListener((btn, checked) -> {
            RegionPatch.setEnabled(this, checked);
            RegionPatch.sync(this);
            regionStatus.setText(RegionPatch.getStatus(this));
        });

        switchUnlock.setChecked(UnlockProxySettings.isEnabled(this));
        switchUnlock.setOnCheckedChangeListener((btn, checked) -> {
            UnlockProxySettings.setEnabled(this, checked);
            unlockStatus.setText(checked
                    ? UnlockProxy.status() + " — нажмите «Перезапустить»"
                    : "выключен — нажмите «Перезапустить»");
        });

        switchAutoTunnel.setChecked(AutoTunnelSettings.isEnabled(this));
        switchAutoTunnel.setOnCheckedChangeListener((btn, checked) -> {
            AutoTunnelSettings.setEnabled(this, checked);
            autoTunnelStatus.setText(checked ? "запускается…" : "выключен (работа напрямую)");
            new Thread(() -> {
                CoreService.syncAutoTunnel(this);
                refreshAutoTunnelStatusAsync();
            }, "settings-autotunnel-toggle").start();
        });

        switchWeakWifi.setChecked(AutoTunnelSettings.isWeakWifiMode(this));
        switchWeakWifi.setOnCheckedChangeListener((btn, checked) -> {
            AutoTunnelSettings.setWeakWifiMode(this, checked);
            AutoTunnelClient.setWeakWifiModeAsync(checked);
            autoTunnelStatus.postDelayed(this::refreshAutoTunnelStatusAsync, 600);
        });

        switchScratch.setChecked(ScratchRedirect.isEnabled(this));
        switchScratch.setOnCheckedChangeListener((btn, checked) -> {
            ScratchRedirect.setEnabled(this, checked);
            if (checked && !ScratchRedirect.hasAccess(this)) {
                requestAllFilesAccess();
                refreshScratchStatus();
                return;
            }
            Toast.makeText(this,
                    checked ? "Переношу файлы и перезапускаю движок…"
                            : "Возвращаю файлы в закрытую папку…",
                    Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                stopService(new Intent(this, CoreService.class));
                try { Thread.sleep(1200); } catch (InterruptedException ignore) {}
                String err = ScratchRedirect.apply(this);
                runOnUiThread(() -> {
                    if (err != null && err.startsWith("no-access")) {
                        requestAllFilesAccess();
                    } else if (err != null && !err.startsWith("ok")) {
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    }
                    Intent svc = new Intent(this, CoreService.class);
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                    else startService(svc);
                    refreshAll();
                });
            }, "settings-scratch").start();
        });

        switchBoot.setChecked(BootSettings.isEnabled(this));
        switchBoot.setOnCheckedChangeListener((btn, checked) ->
                BootSettings.setEnabled(this, checked));
    }

    private void setupCollapsible(int headerId, int contentId, String title) {
        TextView header = findViewById(headerId);
        android.view.View content = findViewById(contentId);
        if (header == null || content == null) return;
        header.setOnClickListener(v -> {
            boolean show = content.getVisibility() != android.view.View.VISIBLE;
            content.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
            header.setText((show ? "▾ " : "▸ ") + title);
        });
    }

    private void refreshAll() {
        String verdict = Supervisor.verdict();
        verdictView.setText(verdict.toUpperCase());
        if ("green".equals(verdict)) verdictView.setTextColor(0xFF3FB950);
        else if ("yellow".equals(verdict)) verdictView.setTextColor(0xFFD29922);
        else verdictView.setTextColor(0xFFFF7B72);

        StringBuilder sb = new StringBuilder();
        sb.append(Supervisor.diagText().trim()).append("\n");
        sb.append("runtime: ").append(readRuntimeVersion()).append("\n");
        sb.append("cli: ").append(readCliSummary()).append("\n");
        sb.append("unlock: ").append(UnlockProxySettings.isEnabled(this)
                ? UnlockProxy.status() : "выключен").append("\n");
        List<String> pkgs = listInstalledPkgs();
        sb.append("pkg (").append(pkgs.size()).append("): ");
        if (pkgs.isEmpty()) {
            sb.append("нет установленных пакетов");
        } else {
            int limit = Math.min(pkgs.size(), 8);
            for (int i = 0; i < limit; i++) {
                if (i > 0) sb.append(", ");
                sb.append(pkgs.get(i));
            }
            if (pkgs.size() > limit) sb.append(" …");
        }
        diagSummary.setText(sb.toString());

        String lanUrl = CoreService.currentWebdeskUrl();
        String localUrl = CoreService.currentLocalWebdeskUrl();
        if (lanUrl != null) {
            webdeskInfo.setText("LAN:   " + lanUrl + "\nLocal: " + localUrl
                    + "\nSSH:   0.0.0.0:8023 (authorized_keys)");
        } else {
            webdeskInfo.setText("webdesk запускается или остановлен");
        }

        regionStatus.setText(RegionPatch.getStatus(this));
        unlockStatus.setText(UnlockProxySettings.isEnabled(this)
                ? UnlockProxy.status() : "выключен");
        refreshChatBackupStatus();
        refreshScratchStatus();
        refreshBatteryStatus();
        refreshAutoTunnelStatusAsync();
        refreshStorageAsync();
    }

    private void refreshAutoTunnelStatusAsync() {
        if (autoTunnelStatus == null) return;
        final boolean enabled = AutoTunnelSettings.isEnabled(this);
        new Thread(() -> {
            String line = AutoTunnelClient.summaryLine(enabled);
            runOnUiThread(() -> {
                if (autoTunnelStatus != null) autoTunnelStatus.setText(line);
            });
        }, "autotunnel-status").start();
    }

    private void rotateTunnelNow() {
        autoTunnelStatus.setText("подбор нового сервера…");
        new Thread(() -> {
            boolean ok = AutoTunnelClient.rotateNode(true);
            String line = AutoTunnelClient.summaryLine(AutoTunnelSettings.isEnabled(this));
            runOnUiThread(() -> {
                autoTunnelStatus.setText(line);
                Toast.makeText(this, ok ? "Сервер обновлён" : "Не удалось подобрать сервер",
                        Toast.LENGTH_SHORT).show();
            });
        }, "autotunnel-rotate").start();
    }

    private void testGoogleConnectivity() {
        autoTunnelStatus.setText("полная проверка Google AI, Cloud Code, GitHub и IP…");
        new Thread(() -> {
            JSONObject diag = AutoTunnelSettings.isEnabled(this) ? AutoTunnelClient.fetchDiag() : null;
            if (diag != null) {
                boolean gOk = diag.optBoolean("googleOk", false);
                int gMs = diag.optInt("googleMs", 0);
                boolean ghOk = diag.optBoolean("githubOk", false);
                int ghMs = diag.optInt("githubMs", 0);
                String country = diag.optString("egressCountry", diag.optString("country", ""));
                String ip = diag.optString("egressIp", "");
                String gErr = diag.optString("googleError", "");
                StringBuilder sb = new StringBuilder();
                if (!country.isEmpty()) {
                    sb.append("Выход: ").append(country);
                    if (!ip.isEmpty()) sb.append(" (").append(ip).append(")");
                    sb.append("\n");
                }
                sb.append("Google AI + Cloud Code: ")
                        .append(gOk ? (gMs + " мс ✓") : ("ошибка" + (gErr.isEmpty() ? "" : " (" + gErr + ")")))
                        .append("  |  GitHub: ")
                        .append(ghOk ? (ghMs + " мс ✓") : "ошибка");
                final String msg = sb.toString();
                runOnUiThread(() -> {
                    autoTunnelStatus.setText(msg);
                    Toast.makeText(this, gOk ? "Канал Google OK (" + gMs + " мс)" : "Проблема с Google AI",
                            Toast.LENGTH_LONG).show();
                });
                return;
            }
            String geminiRes;
            String ccRes;
            String ghRes;
            long t0 = System.currentTimeMillis();
            try {
                java.net.Socket s1 = ConnectRelay.dialUpstream(this, "generativelanguage.googleapis.com", 443);
                long ms1 = System.currentTimeMillis() - t0;
                s1.close();
                geminiRes = "Gemini: " + ms1 + " мс ✓";
            } catch (Exception e) {
                geminiRes = "Gemini: ошибка";
            }
            long t1 = System.currentTimeMillis();
            try {
                java.net.Socket s2 = ConnectRelay.dialUpstream(this, "daily-cloudcode-pa.googleapis.com", 443);
                long ms2 = System.currentTimeMillis() - t1;
                s2.close();
                ccRes = "Cloud Code: " + ms2 + " мс ✓";
            } catch (Exception e) {
                ccRes = "Cloud Code: ошибка";
            }
            long t2 = System.currentTimeMillis();
            try {
                java.net.Socket s3 = ConnectRelay.dialUpstream(this, "api.github.com", 443);
                long ms3 = System.currentTimeMillis() - t2;
                s3.close();
                ghRes = "GitHub: " + ms3 + " мс ✓";
            } catch (Exception e) {
                ghRes = "GitHub: ошибка";
            }
            final String msg = geminiRes + "  |  " + ccRes + "\n" + ghRes;
            runOnUiThread(() -> {
                autoTunnelStatus.setText(msg);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            });
        }, "test-google").start();
    }

    private void openNodePicker() {
        new Thread(() -> {
            org.json.JSONArray nodes = AutoTunnelClient.fetchNodes();
            runOnUiThread(() -> {
                if (nodes == null || nodes.length() == 0) {
                    Toast.makeText(this, "Пул серверов пуст — нажмите «Сменить сервер»", Toast.LENGTH_SHORT).show();
                    return;
                }
                String[] labels = new String[nodes.length()];
                int[] indices = new int[nodes.length()];
                for (int i = 0; i < nodes.length(); i++) {
                    org.json.JSONObject n = nodes.optJSONObject(i);
                    indices[i] = n != null ? n.optInt("index", i) : i;
                    String name = n != null ? n.optString("name", "node") : "node";
                    int ms = n != null ? n.optInt("latencyMs", 0) : 0;
                    boolean eu = n != null && n.optBoolean("eu", false);
                    boolean active = n != null && n.optBoolean("active", false);
                    boolean standby = n != null && n.optBoolean("standby", false);
                    labels[i] = (eu ? "🇪🇺 " : "") + name + (ms > 0 ? " · " + ms + " мс" : "")
                            + (active ? " ✓" : (standby ? " ⚡ резерв" : ""));
                }
                new android.app.AlertDialog.Builder(this)
                        .setTitle("Выбор сервера")
                        .setItems(labels, (d, which) -> {
                            int targetIdx = indices[which];
                            autoTunnelStatus.setText("подключение к " + labels[which] + "…");
                            new Thread(() -> {
                                boolean ok = AutoTunnelClient.selectNode(targetIdx);
                                String line = AutoTunnelClient.summaryLine(AutoTunnelSettings.isEnabled(this));
                                runOnUiThread(() -> {
                                    autoTunnelStatus.setText(line);
                                    Toast.makeText(this, ok ? "Сервер переключён" : "Сервер недоступен", Toast.LENGTH_SHORT).show();
                                });
                            }, "autotunnel-select").start();
                        })
                        .setNegativeButton("Отмена", null)
                        .show();
            });
        }, "autotunnel-nodes").start();
    }

    private void saveCustomProxy() {
        String raw = proxyInput.getText().toString().trim();
        if (raw.isEmpty()) {
            ProxySettings.set(this, "");
            AutoTunnelSettings.setRelayUrl(this, "");
            ConnectRelay.clearNetworkCaches();
            new Thread(() -> {
                CoreService.syncAutoTunnel(this);
                refreshAutoTunnelStatusAsync();
            }, "settings-clear-custom").start();
            Toast.makeText(this, "Очищено — включён авто-режим", Toast.LENGTH_SHORT).show();
            return;
        }
        if (AutoTunnelSettings.isPersonalTunnelInput(raw)) {
            ProxySettings.set(this, "");
            AutoTunnelSettings.setRelayUrl(this, raw);
            AutoTunnelSettings.setEnabled(this, true);
            switchAutoTunnel.setChecked(true);
            ConnectRelay.clearNetworkCaches();
            autoTunnelStatus.setText("подключение к личному серверу/подписке…");
            new Thread(() -> {
                CoreService.syncAutoTunnel(this);
                refreshAutoTunnelStatusAsync();
            }, "settings-personal-vpn").start();
            Toast.makeText(this, "Личный ключ / подписка сохранены", Toast.LENGTH_SHORT).show();
            return;
        }
        String err = ProxySettings.validate(raw);
        if (err != null) {
            Toast.makeText(this, err, Toast.LENGTH_LONG).show();
            return;
        }
        AutoTunnelSettings.setRelayUrl(this, "");
        ProxySettings.set(this, raw);
        ConnectRelay.clearNetworkCaches();
        Toast.makeText(this, "Прокси сохранён", Toast.LENGTH_SHORT).show();
        refreshAutoTunnelStatusAsync();
    }

    private void refreshStorageAsync() {
        storageSummary.setText("Подсчёт места…");
        new Thread(() -> {
            long rt = dirSize(new File(getFilesDir(), CoreService.RUNTIME_DIR));
            long pkgDebCache = dirSize(new File(getFilesDir(), CoreService.RUNTIME_DIR + "/pkg/cache"));
            long usr = dirSize(new File(getFilesDir(), "usr"));
            long goLocal = dirSize(new File(getFilesDir(), ".local"));
            long cache = dirSize(getCacheDir());
            long free = getFilesDir().getUsableSpace();
            String txt = "Свободно:      " + fmtBytes(free) + "\n"
                    + "Рантайм:       " + fmtBytes(rt) + "\n"
                    + "Пакеты (usr):  " + fmtBytes(usr) + "\n"
                    + "Go (.local):   " + fmtBytes(goLocal) + "\n"
                    + "Кэш .deb:      " + fmtBytes(pkgDebCache) + "\n"
                    + "Кэш Go и логи: " + fmtBytes(cache);
            runOnUiThread(() -> storageSummary.setText(txt));
        }, "storage-calc").start();
    }

    private void cleanCaches() {
        storageSummary.setText("Очищаю кэш…");
        new Thread(() -> {
            long freed = 0;
            File[] targets = new File[]{
                    new File(getFilesDir(), CoreService.RUNTIME_DIR + "/pkg/cache"),
                    new File(getFilesDir(), CoreService.RUNTIME_DIR + "/bin/liblanguage_server.so.orig"),
                    new File(getCacheDir(), "gocache"),
                    new File(getCacheDir(), "update"),
                    new File(getCacheDir(), "engine.log"),
            };
            for (File t : targets) {
                freed += dirSize(t);
                deleteTree(t);
            }
            final long totalFreed = freed;
            runOnUiThread(() -> {
                Toast.makeText(this, "Освобождено: " + fmtBytes(totalFreed),
                        Toast.LENGTH_LONG).show();
                refreshStorageAsync();
            });
        }, "cache-clean").start();
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (java.nio.file.Files.isSymbolicLink(f.toPath())) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) sum += dirSize(k);
        }
        return sum;
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        java.nio.file.Path p = f.toPath();
        if (!java.nio.file.Files.isSymbolicLink(p) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignore) {}
    }

    private static String fmtBytes(long b) {
        if (b >= (1L << 30)) return String.format(java.util.Locale.US, "%.1f ГБ", b / (double) (1L << 30));
        if (b >= (1L << 20)) return String.format(java.util.Locale.US, "%.1f МБ", b / (double) (1L << 20));
        if (b >= 1024) return (b / 1024) + " КБ";
        return b + " Б";
    }

    private void refreshBatteryStatus() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean ignoring = pm != null && Build.VERSION.SDK_INT >= 23
                && pm.isIgnoringBatteryOptimizations(getPackageName());
        if (ignoring) {
            batteryStatus.setText("Фоновый режим: без ограничений ✓ (работает даже при закрытом окне)");
            batteryStatus.setTextColor(0xFF3FB950);
            batteryBtn.setVisibility(android.view.View.GONE);
        } else {
            batteryStatus.setText("Фоновый режим: ограничен Android (система может усыплять при закрытии)");
            batteryStatus.setTextColor(0xFFD29922);
            batteryBtn.setVisibility(android.view.View.VISIBLE);
        }
    }

    private void requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignore) {}
        }
    }

    private void refreshScratchStatus() {
        boolean enabled = ScratchRedirect.isEnabled(this);
        if (!enabled) {
            scratchStatus.setText("выключено — файлы в закрытой папке приложения");
        } else if (!ScratchRedirect.hasAccess(this)) {
            scratchStatus.setText("нет доступа к памяти — выдайте разрешение");
        } else {
            scratchStatus.setText("файлы в Download/Antigravity/scratch");
        }
    }

    private void refreshChatBackupStatus() {
        if (chatBackupStatus == null) return;
        chatBackupStatus.setText(ChatPersistence.statusSummary(this));
    }

    private void backupChatsNow() {
        if (!ScratchRedirect.hasAccess(this)) {
            requestAllFilesAccess();
            refreshChatBackupStatus();
            return;
        }
        Toast.makeText(this, "Сохраняю чаты…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String res = ChatPersistence.backupNow(this);
            runOnUiThread(() -> {
                Toast.makeText(this,
                        res.startsWith("ok") ? "Чаты сохранены в Download/Antigravity/chats_backup"
                                : "Резервная копия: " + res,
                        Toast.LENGTH_SHORT).show();
                refreshChatBackupStatus();
            });
        }, "settings-chat-backup").start();
    }

    private void restoreChatsNow() {
        if (!ScratchRedirect.hasAccess(this)) {
            requestAllFilesAccess();
            refreshChatBackupStatus();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Восстановить чаты?")
                .setMessage("Чаты будут восстановлены из Download/Antigravity/chats_backup, а движок перезапустится.")
                .setPositiveButton("Восстановить", (d, w) -> {
                    Toast.makeText(this, "Восстанавливаю чаты…", Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        stopService(new Intent(this, CoreService.class));
                        try { Thread.sleep(1000); } catch (InterruptedException ignore) {}
                        String res = ChatPersistence.forceRestore(this);
                        runOnUiThread(() -> {
                            Toast.makeText(this,
                                    res.startsWith("ok") ? "Чаты восстановлены, запускаю движок…"
                                            : "Восстановление: " + res,
                                    Toast.LENGTH_LONG).show();
                            Intent svc = new Intent(this, CoreService.class);
                            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                            else startService(svc);
                            refreshAll();
                        });
                    }, "settings-chat-restore").start();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void exportChatsZipNow() {
        if (!ScratchRedirect.hasAccess(this)) {
            requestAllFilesAccess();
            return;
        }
        Toast.makeText(this, "Создаю архив чатов…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                File zip = ChatPersistence.exportChatsToZip(this);
                runOnUiThread(() -> Toast.makeText(this,
                        "Сохранено: Download/Antigravity/" + zip.getName(),
                        Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Ошибка экспорта: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }, "settings-chat-zip-export").start();
    }

    private void importChatsZipFromUri(Uri uri) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Импортировать чаты из .zip?")
                .setMessage("Архив будет проверен на целостность, чаты восстановятся, а движок перезапустится.")
                .setPositiveButton("Импортировать", (d, w) -> {
                    Toast.makeText(this, "Проверяю и импортирую архив…", Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        stopService(new Intent(this, CoreService.class));
                        try { Thread.sleep(1000); } catch (InterruptedException ignore) {}
                        String res;
                        try (InputStream in = getContentResolver().openInputStream(uri)) {
                            if (in == null) throw new IllegalStateException("Не удалось открыть файл");
                            res = ChatPersistence.importChatsFromZip(this, in);
                        } catch (Exception e) {
                            res = "error: " + e.getMessage();
                        }
                        final String finalRes = res;
                        runOnUiThread(() -> {
                            Toast.makeText(this,
                                    finalRes.startsWith("ok") ? "Чаты импортированы, запускаю движок…"
                                            : "Ошибка импорта: " + finalRes,
                                    Toast.LENGTH_LONG).show();
                            Intent svc = new Intent(this, CoreService.class);
                            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                            else startService(svc);
                            refreshAll();
                        });
                    }, "settings-chat-zip-import").start();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void checkUpdates() {
        updateStatus.setText("Проверяю GitHub Releases…");
        new Thread(() -> {
            try {
                Proxy relayProxy = new Proxy(Proxy.Type.HTTP,
                        new InetSocketAddress("127.0.0.1", CoreService.RELAY_UI_PORT));
                HttpURLConnection c = (HttpURLConnection)
                        new URL(LATEST_RELEASE_API).openConnection(relayProxy);
                c.setConnectTimeout(10_000);
                c.setReadTimeout(10_000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "Antigravity-Android/" + appVersionCode);
                int code = c.getResponseCode();
                if (code == 404) {
                    c.disconnect();
                    runOnUiThread(() -> updateStatus.setText(
                            "Репозиторий приватный — откройте «Релизы GitHub» в браузере."));
                    return;
                }
                if (code != 200) {
                    c.disconnect();
                    runOnUiThread(() -> updateStatus.setText(
                            "GitHub ответил HTTP " + code + " — проверьте через «Релизы GitHub»."));
                    return;
                }
                String body = readAllString(c.getInputStream());
                c.disconnect();
                JSONObject rel = new JSONObject(body);
                String tag = rel.optString("tag_name", "");
                String htmlUrl = rel.optString("html_url", RELEASES_URL);
                latestReleaseUrl = htmlUrl;
                latestApkUrl = null;
                latestShaUrl = null;
                org.json.JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        String n = a.optString("name", "");
                        String dl = a.optString("browser_download_url", "");
                        if (n.equals("Antigravity.apk")) latestApkUrl = dl;
                        else if (n.equals("SHA256SUMS")) latestShaUrl = dl;
                    }
                }
                int remoteVer = parseVersionNumber(tag);
                int localVer = parseVersionNumber(appVersionName);
                runOnUiThread(() -> {
                    if (remoteVer > localVer) {
                        updateStatus.setText("Доступно обновление: " + tag
                                + " (установлена v" + appVersionName + ").");
                        installUpdateBtn.setVisibility(latestApkUrl != null
                                ? android.view.View.VISIBLE : android.view.View.GONE);
                    } else if (remoteVer > 0) {
                        updateStatus.setText("Установлена актуальная версия (v"
                                + appVersionName + ", последний релиз: " + tag + ").");
                        installUpdateBtn.setVisibility(android.view.View.GONE);
                    } else {
                        updateStatus.setText("Последний релиз: " + tag);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> updateStatus.setText(
                        "Не удалось проверить: " + e.getMessage()));
            }
        }, "update-check").start();
    }

    private void downloadAndInstallUpdate() {
        final String apkUrl = latestApkUrl;
        if (apkUrl == null || apkUrl.isEmpty()) {
            openUrl(latestReleaseUrl);
            return;
        }
        installUpdateBtn.setEnabled(false);
        updateStatus.setText("Скачиваю Antigravity.apk…");
        new Thread(() -> {
            try {
                Proxy relayProxy = new Proxy(Proxy.Type.HTTP,
                        new InetSocketAddress("127.0.0.1", CoreService.RELAY_UI_PORT));
                File dir = ScratchRedirect.hasAccess(this)
                        ? android.os.Environment.getExternalStoragePublicDirectory(
                                android.os.Environment.DIRECTORY_DOWNLOADS)
                        : new File(getCacheDir(), "update");
                if (dir == null) dir = new File(getCacheDir(), "update");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File apk = new File(dir, "Antigravity.apk");
                HttpURLConnection c = (HttpURLConnection) new URL(apkUrl).openConnection(relayProxy);
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(15_000);
                c.setReadTimeout(120_000);
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                try (InputStream in = c.getInputStream();
                     java.io.FileOutputStream fos = new java.io.FileOutputStream(apk)) {
                    byte[] buf = new byte[32768];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        md.update(buf, 0, n);
                        total += n;
                    }
                    final long mb = total / (1024 * 1024);
                    runOnUiThread(() -> updateStatus.setText("Скачано " + mb + " МБ, проверяю…"));
                }
                c.disconnect();
                if (latestShaUrl != null && !latestShaUrl.isEmpty()) {
                    HttpURLConnection sc = (HttpURLConnection)
                            new URL(latestShaUrl).openConnection(relayProxy);
                    sc.setConnectTimeout(10_000);
                    sc.setReadTimeout(15_000);
                    String sums = readAllString(sc.getInputStream());
                    sc.disconnect();
                    String got = hexBytes(md.digest());
                    if (!sums.toLowerCase().contains(got)) {
                        throw new IllegalStateException("SHA-256 не совпал с SHA256SUMS");
                    }
                }
                runOnUiThread(() -> {
                    installUpdateBtn.setEnabled(true);
                    updateStatus.setText("APK сохранён: " + apk.getAbsolutePath());
                    launchApkInstaller(apk);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    installUpdateBtn.setEnabled(true);
                    updateStatus.setText("Ошибка скачивания: " + e.getMessage());
                });
            }
        }, "apk-download").start();
    }

    private void installFromDownloads() {
        File dlDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS);
        File newest = null;
        File[] files = dlDir != null ? dlDir.listFiles() : null;
        if (files != null) {
            for (File f : files) {
                String n = f.getName().toLowerCase();
                if (f.isFile() && n.startsWith("antigravity") && n.endsWith(".apk")) {
                    if (newest == null || f.lastModified() > newest.lastModified()) {
                        newest = f;
                    }
                }
            }
        }
        if (newest == null) {
            Toast.makeText(this, "В папке Download не найден Antigravity.apk",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final File src = newest;
        updateStatus.setText("Подготавливаю установку: " + src.getName());
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "update");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File dst = new File(dir, "Antigravity.apk");
                try (FileInputStream in = new FileInputStream(src);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                runOnUiThread(() -> launchApkInstaller(dst));
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Не удалось подготовить APK: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }, "apk-local-stage").start();
    }

    private void launchApkInstaller(File apkFile) {
        try {
            Uri uri = androidx.core.content.FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", apkFile);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "Откройте Antigravity.apk в «Загрузках» через Файлы",
                    Toast.LENGTH_LONG).show();
        }
    }

    private static String hexBytes(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    static int parseVersionNumber(String tag) {
        if (tag == null) return 0;
        String clean = tag.replaceFirst("^[a-zA-Z-]+", "");
        String[] parts = clean.split("\\.");
        if (parts.length >= 2) {
            try {
                int major = Integer.parseInt(parts[0].replaceAll("\\D", ""));
                int minor = Integer.parseInt(parts[1].replaceAll("\\D", ""));
                int patch = parts.length >= 3 && !parts[2].replaceAll("\\D", "").isEmpty()
                        ? Integer.parseInt(parts[2].replaceAll("\\D", ""))
                        : 0;
                return major * 10000 + minor * 100 + patch;
            } catch (Exception ignore) {}
        }
        Matcher m = Pattern.compile("(\\d+)").matcher(tag);
        int last = 0;
        while (m.find()) {
            try { last = Integer.parseInt(m.group(1)); } catch (Exception ignore) {}
        }
        return last;
    }

    private String readCliSummary() {
        java.util.List<String> ok = new java.util.ArrayList<>();
        File bin = new File(getFilesDir(), CoreService.RUNTIME_DIR + "/bin");
        if (new File(bin, "rg").exists()) ok.add("rg");
        if (new File(bin, "jq").exists()) ok.add("jq");
        if (new File(getFilesDir(), "usr/glibc/bin/git").isFile()) ok.add("git");
        if (new File(getFilesDir(), "usr/glibc/bin/python3").isFile()) ok.add("python");
        boolean bootstrapped = new File(getFilesDir(), CoreService.RUNTIME_DIR + "/.cli_bootstrapped").isFile();
        return String.join(", ", ok) + (bootstrapped ? " ✓" : " (идёт доустановка)");
    }

    private void openWebdesk() {
        String url = CoreService.currentLocalWebdeskUrl();
        if (url == null) {
            Toast.makeText(this, "webdesk ещё не запущен", Toast.LENGTH_SHORT).show();
            return;
        }
        openUrl(url);
    }

    private void copyWebdeskUrl() {
        String url = CoreService.currentWebdeskUrl();
        if (url == null) {
            Toast.makeText(this, "webdesk ещё не запущен", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("webdesk URL", url));
            Toast.makeText(this, "Скопировано: " + url, Toast.LENGTH_SHORT).show();
        }
    }

    private void shareFullDiagnostics() {
        new Thread(() -> {
            try {
                StringBuilder report = new StringBuilder();
                report.append("=== Antigravity for Android Diagnostics ===\n");
                report.append("App: v").append(appVersionCode)
                        .append(" (").append(appVersionName).append(")\n");
                report.append("Android: ").append(Build.VERSION.RELEASE)
                        .append(" (API ").append(Build.VERSION.SDK_INT).append(") ")
                        .append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
                report.append("Runtime: ").append(readRuntimeVersion()).append("\n");
                report.append("Relay: ").append(ConnectRelay.status()).append("\n");
                report.append("UnlockProxy: ").append(UnlockProxy.status()).append("\n");
                report.append("RegionPatch: ").append(RegionPatch.getStatus(this)).append("\n");
                report.append("Installed pkg: ").append(listInstalledPkgs()).append("\n\n");
                report.append("=== Supervisor ===\n").append(Supervisor.diagText()).append("\n");

                File supLog = new File(getCacheDir(), "supervisor.log");
                if (supLog.isFile()) {
                    report.append("=== supervisor.log ===\n")
                            .append(readTail(supLog, 64_000)).append("\n\n");
                }
                File engLog = new File(getCacheDir(), "engine.log");
                if (engLog.isFile()) {
                    report.append("=== engine.log (tail) ===\n")
                            .append(readTail(engLog, 256_000)).append("\n");
                }

                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME,
                        "antigravity-v" + appVersionCode + "-diag.txt");
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                Uri uri = MediaStore.Files.getContentUri("external");
                Uri out = getContentResolver().insert(uri, cv);
                if (out == null) throw new IllegalStateException("MediaStore insert failed");
                try (OutputStream os = getContentResolver().openOutputStream(out)) {
                    os.write(report.toString().getBytes(StandardCharsets.UTF_8));
                }
                runOnUiThread(() -> {
                    Intent share = new Intent(Intent.ACTION_SEND);
                    share.setType("text/plain");
                    share.putExtra(Intent.EXTRA_STREAM, out);
                    share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(share, "Отправить диагностику Antigravity"));
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Не удалось собрать отчёт: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "diag-export").start();
    }

    private String readRuntimeVersion() {
        try {
            File f = new File(getFilesDir(), CoreService.RUNTIME_DIR + "/.installed");
            if (!f.isFile()) return "не распакован";
            return new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "?";
        }
    }

    private List<String> listInstalledPkgs() {
        List<String> out = new ArrayList<>();
        File dir = new File(getFilesDir(), CoreService.RUNTIME_DIR + "/pkg");
        File[] entries = dir.listFiles();
        if (entries == null) return out;
        for (File e : entries) {
            if (e.isDirectory() && new File(e, ".installed").isFile()) {
                out.add(e.getName());
            }
        }
        Collections.sort(out);
        return out;
    }

    private static String readTail(File f, int maxBytes) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - maxBytes);
            raf.seek(start);
            byte[] b = new byte[(int) (len - start)];
            raf.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "(read error: " + e.getMessage() + ")";
        }
    }

    private static String readAllString(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private void requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        }
    }

    private void openUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось открыть ссылку: " + e.getMessage(),
                    Toast.LENGTH_SHORT).show();
        }
    }
}
