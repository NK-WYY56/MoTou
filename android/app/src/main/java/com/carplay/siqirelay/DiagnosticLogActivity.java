package com.carplay.siqirelay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;
import com.carplay.siqirelay.ui.DiPlayStyle;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Android diagnostic log viewer, environment self-checker, root-cause summary,
 * and .txt file exporter (mirroring iOS SiqiLogViewController).
 */
public class DiagnosticLogActivity extends Activity {
    private static final int REQ_SAVE_TXT = 2001;

    private DiPlayStyle.Palette palette;
    private BridgeService bridgeService;
    private boolean isBound = false;

    private Button btnBack;
    private Button btnCopy;
    private Button btnExport;
    private Button btnSelfCheck;
    private Button btnClear;
    private TextView tvTitle;
    private TextView tvEnv;
    private TextView tvStage;
    private TextView tvHeadline;
    private TextView tvDetails;
    private TextView tvLogs;
    private ScrollView scrollLogs;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MoTouDiagUiWorker");
        t.setDaemon(true);
        return t;
    });
    private int lastLineCount = -1;
    private String pendingSaveContent = null;

    private final Runnable refreshTick = new Runnable() {
        @Override
        public void run() {
            refreshDiagnostics(false);
            uiHandler.postDelayed(this, 1000L);
        }
    };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            bridgeService = ((BridgeService.LocalBinder) binder).getService();
            isBound = true;
            refreshDiagnostics(true);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bridgeService = null;
            isBound = false;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_diagnostic_log);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.diag_root));

        initViews();
        applyTheme();
        bindActions();

        Intent sIntent = new Intent(this, BridgeService.class);
        bindService(sIntent, serviceConnection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        lastLineCount = -1;
        refreshDiagnostics(true);
        uiHandler.removeCallbacks(refreshTick);
        uiHandler.postDelayed(refreshTick, 1000L);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(refreshTick);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.diag_root));
        applyTheme();
        refreshDiagnostics(false);
    }

    private void initViews() {
        btnBack = findViewById(R.id.btn_diag_back);
        btnCopy = findViewById(R.id.btn_diag_copy);
        btnExport = findViewById(R.id.btn_diag_export);
        btnSelfCheck = findViewById(R.id.btn_diag_self_check);
        btnClear = findViewById(R.id.btn_diag_clear);
        tvTitle = findViewById(R.id.tv_diag_title);
        tvEnv = findViewById(R.id.tv_diag_env);
        tvStage = findViewById(R.id.tv_diag_stage);
        tvHeadline = findViewById(R.id.tv_diag_headline);
        tvDetails = findViewById(R.id.tv_diag_details);
        tvLogs = findViewById(R.id.tv_diag_logs);
        scrollLogs = findViewById(R.id.scroll_diag_logs);
    }

    private void applyTheme() {
        DiPlayStyle.styleCard(findViewById(R.id.card_diag_summary), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_diag_logs), palette);
        tvTitle.setTextColor(palette.textPrimary);
        tvEnv.setTextColor(palette.textSecondary);
        tvStage.setTextColor(palette.accent);
        tvDetails.setTextColor(palette.textSecondary);
        tvLogs.setTextColor(palette.textPrimary);

        DiPlayStyle.styleSecondaryButton(btnBack, palette);
        DiPlayStyle.styleSecondaryButton(btnCopy, palette);
        DiPlayStyle.stylePrimaryButton(btnExport, palette);
        DiPlayStyle.stylePrimaryButton(btnSelfCheck, palette);
        DiPlayStyle.styleSecondaryButton(btnClear, palette);
    }

    private void bindActions() {
        btnBack.setOnClickListener(v -> finish());

        btnCopy.setOnClickListener(v -> {
            btnCopy.setEnabled(false);
            btnCopy.setText("生成中");
            worker.execute(() -> {
                String report = MoTouDiagnosticLogger.getInstance(this).buildExportReport(this, bridgeService);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("MoTou Android Diagnostic Report", report));
                    }
                    btnCopy.setEnabled(true);
                    btnCopy.setText("已复制");
                    Toast.makeText(this, "已复制完整诊断报告到剪贴板", Toast.LENGTH_SHORT).show();
                    uiHandler.postDelayed(() -> {
                        if (!isFinishing() && !isDestroyed()) btnCopy.setText("复制");
                    }, 1500L);
                });
            });
        });

        btnExport.setOnClickListener(v -> showExportChooser());

        btnSelfCheck.setOnClickListener(v -> {
            btnSelfCheck.setEnabled(false);
            btnSelfCheck.setText("正在自检…");
            worker.execute(() -> {
                MoTouDiagnosticLogger.getInstance(this).runEnvironmentSelfCheck(this, bridgeService);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    btnSelfCheck.setEnabled(true);
                    btnSelfCheck.setText("本机环境自检");
                    lastLineCount = -1;
                    refreshDiagnostics(true);
                    Toast.makeText(this, "自检完成", Toast.LENGTH_SHORT).show();
                });
            });
        });

        btnClear.setOnClickListener(v -> {
            MoTouDiagnosticLogger.getInstance(this).clearLogs();
            lastLineCount = -1;
            refreshDiagnostics(true);
        });
    }

    private void showExportChooser() {
        String[] options = new String[]{
                "分享 .txt 诊断日志文件（微信 / QQ / 邮件）",
                "保存 .txt 文件到手机存储"
        };
        new AlertDialog.Builder(this)
                .setTitle("导出诊断日志")
                .setItems(options, (dialog, which) -> {
                    if (which == 0) {
                        shareExportFile();
                    } else {
                        saveExportFileViaDocumentPicker();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void shareExportFile() {
        btnExport.setEnabled(false);
        btnExport.setText("打包中");
        worker.execute(() -> {
            try {
                File txtFile = MoTouDiagnosticLogger.getInstance(this).writeExportFile(this, bridgeService);
                Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".motou.diagprovider", txtFile);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    btnExport.setEnabled(true);
                    btnExport.setText("导出");
                    Intent share = new Intent(Intent.ACTION_SEND);
                    share.setType("text/plain");
                    share.putExtra(Intent.EXTRA_SUBJECT, txtFile.getName());
                    share.putExtra(Intent.EXTRA_STREAM, uri);
                    share.setClipData(ClipData.newRawUri(txtFile.getName(), uri));
                    share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(share, "分享摩投诊断日志文件"));
                });
            } catch (Throwable t) {
                String fallback = MoTouDiagnosticLogger.getInstance(this).buildExportReport(this, bridgeService);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    btnExport.setEnabled(true);
                    btnExport.setText("导出");
                    Intent share = new Intent(Intent.ACTION_SEND);
                    share.setType("text/plain");
                    share.putExtra(Intent.EXTRA_TEXT, fallback);
                    startActivity(Intent.createChooser(share, "分享摩投诊断日志"));
                });
            }
        });
    }

    private void saveExportFileViaDocumentPicker() {
        btnExport.setEnabled(false);
        btnExport.setText("准备中");
        worker.execute(() -> {
            String report = MoTouDiagnosticLogger.getInstance(this).buildExportReport(this, bridgeService);
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                btnExport.setEnabled(true);
                btnExport.setText("导出");
                pendingSaveContent = report;
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("text/plain");
                intent.putExtra(Intent.EXTRA_TITLE, "MoTou-Android-Diag-" + stamp + ".txt");
                try {
                    startActivityForResult(intent, REQ_SAVE_TXT);
                } catch (Exception e) {
                    Toast.makeText(this, "无法打开文件选择器，改用系统分享", Toast.LENGTH_SHORT).show();
                    shareExportFile();
                }
            });
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SAVE_TXT && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri targetUri = data.getData();
            final String content = pendingSaveContent != null
                    ? pendingSaveContent
                    : MoTouDiagnosticLogger.getInstance(this).buildExportReport(this, bridgeService);
            pendingSaveContent = null;
            worker.execute(() -> {
                try (OutputStream os = getContentResolver().openOutputStream(targetUri)) {
                    if (os != null) {
                        os.write(content.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                    runOnUiThread(() -> Toast.makeText(this, "诊断日志 .txt 文件已保存", Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "保存失败: " + e.getMessage(), Toast.LENGTH_LONG).show());
                }
            });
        }
    }

    private void refreshDiagnostics(boolean scrollToBottom) {
        MoTouDiagnosticLogger logger = MoTouDiagnosticLogger.getInstance(this);
        tvEnv.setText(logger.quickHeaderSummary(this));

        MoTouDiagnosticLogger.DiagnosisReport report = logger.analyze(this, bridgeService);
        tvStage.setText(report.stageSummary);
        tvHeadline.setText(report.headline);
        if (report.severity == MoTouDiagnosticLogger.DiagnosisReport.SEVERITY_OK) {
            tvHeadline.setTextColor(palette.success);
        } else if (report.severity == MoTouDiagnosticLogger.DiagnosisReport.SEVERITY_WARN) {
            tvHeadline.setTextColor(palette.warning);
        } else {
            tvHeadline.setTextColor(palette.danger);
        }

        StringBuilder bullets = new StringBuilder();
        for (String c : report.likelyCauses) {
            if (bullets.length() > 0) bullets.append('\n');
            bullets.append("• 原因：").append(c);
        }
        for (String s : report.suggestions) {
            if (bullets.length() > 0) bullets.append('\n');
            bullets.append("→ 建议：").append(s);
        }
        tvDetails.setText(bullets.toString());

        List<String> lines = logger.getLinesSnapshot();
        if (lines.size() != lastLineCount) {
            lastLineCount = lines.size();
            if (lines.isEmpty()) {
                tvLogs.setText("暂无日志。请点上方「本机环境自检」，或连接仪表后再回来查看与导出。");
            } else {
                StringBuilder sb = new StringBuilder(lines.size() * 64);
                for (int i = 0; i < lines.size(); i++) {
                    if (i > 0) sb.append('\n');
                    sb.append(lines.get(i));
                }
                tvLogs.setText(sb.toString());
            }
            if (scrollToBottom) {
                scrollLogs.post(() -> scrollLogs.fullScroll(View.FOCUS_DOWN));
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        uiHandler.removeCallbacks(refreshTick);
        worker.shutdown();
        if (isBound) {
            unbindService(serviceConnection);
            isBound = false;
        }
    }
}
