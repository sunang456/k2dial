package com.marvis.k2dial;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.KeyEvent;
import android.net.Uri;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 手机端表盘工具：编辑器跑在 WebView 里，USB 直连由原生层完成。
 * JS 侧通过 window.K2Bridge（本类 Bridge）发起操作，原生层用
 * window.onNativeResult / onNativeProgress / onNativeState 回调。
 */
public class MainActivity extends Activity {

    private static final String ACTION_USB_PERMISSION = "com.marvis.k2dial.USB_PERMISSION";

    /** 构建自证：与 build.sh 的 VERSION 保持一致（v2 固定签名基线）。 */
    static final String APP_VERSION = "0.21.23 (build 44)";

    private static final int REQ_FILE_CHOOSER = 104;
    private ValueCallback<Uri[]> filePathCallback;

    private WebView web;
    private UsbManager usbManager;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private K2Usb usb;
    private K2Protocol proto;
    private int pendingId = -1;
    private int optMode = K2Usb.AUTO;
    private int optPrefix = -1;
    private String lastDiag = "";
    private boolean autoConnect = false;
    private long lastProgressAt = 0L;
    /** 同一轮连接里只强制重新授权一次，避免死循环。 */
    private boolean reauthTried = false;
    private int permToken = 0;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                int id = pendingId;
                pendingId = -1;
                if (granted && device != null) {
                    UsbDevice fresh = K2Usb.findK2(usbManager);
                    openDevice(fresh != null ? fresh : device, id);
                }
                else {
                    emitState("未连接", "USB 授权被拒绝，可重新插拔");
                    reply(id, false, null, "USB 授权被拒绝");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                closeQuietly();
                emitState("未连接", "设备已拔出");
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        web = new WebView(this);
        web.setBackgroundColor(0xFF0F1115);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    try { filePathCallback.onReceiveValue(null); } catch (Exception ignored) { }
                }
                filePathCallback = callback;
                try {
                    Intent i = params.createIntent();
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(i, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    toastMsg("打不开文件选择器");
                    return false;
                }
            }
        });
        web.addJavascriptInterface(new Bridge(), "K2Bridge");
        setContentView(web);
        web.loadUrl("file:///android_asset/editor.html");
        handleAttach(getIntent());

        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_USB_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, f);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAttach(intent);
    }

    private void handleAttach(Intent intent) {
        if (intent == null) return;
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            autoConnect = true;
            emitState("待连接", "检测到 K2 插入，点连接或在高级里开启自动连接");
            main.post(() -> {
                if (web != null) web.evaluateJavascript("window.onNativeAttach&&window.onNativeAttach()", null);
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    results = new Uri[n];
                    for (int k = 0; k < n; k++) {
                        results[k] = data.getClipData().getItemAt(k).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{ data.getData() };
                }
            }
            try { filePathCallback.onReceiveValue(results); } catch (Exception ignored) { }
            filePathCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(receiver); } catch (Exception ignored) { }
        closeQuietly();
        pool.shutdownNow();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    /* ---------- USB ---------- */

    private void startConnect(int id) {
        if (proto != null) {
            reply(id, true, "已连接", null);
            return;
        }
        closeQuietly();
        reauthTried = false;
        UsbDevice device = K2Usb.findK2(usbManager);
        if (device == null) {
            lastDiag = "设备列表：\n" + K2Usb.listDevices(usbManager);
            emitState("未连接", "没找到 K2（0716:5060），检查 OTG 线和系统 OTG 开关");
            reply(id, false, lastDiag, "未找到 K2（VID 0716 / PID 5060）");
            return;
        }
        if (!usbManager.hasPermission(device)) {
            emitState("等待授权", "请在系统弹窗点『允许』（建议勾选始终允许）");
            requestPerm(id);
            return;
        }
        openDevice(device, id);
    }

    /**
     * openDevice 返回 null 时不再盲重试：那是系统没放行或设备被占用，
     * 重试只会让人干等。做法是先强制重新申请一次权限，仍失败就直接报清楚。
     */
    private void openDevice(final UsbDevice device, final int id) {
        pool.execute(() -> {
            emitState("连接中…", "正在打开 USB 设备");
            K2Usb u = new K2Usb();
            try {
                u.connect(usbManager, device, optMode, optPrefix,
                        (stage, done, total) -> {
                            progress(id, stage, done, total);
                            if (done <= 1) emitState("连接中…", stage);
                        });
                usb = u;
                proto = new K2Protocol(u, 1500);
                // 连接阶段已完成握手/破冰，写入流程一律不再重复发 cmd3
                proto.skipCommand3 = true;
                proto.noAck = u.noAck;
                proto.optionalAck = u.optionalAck;
                lastDiag = u.diag();
                String idLine = u.deviceNames.length() == 0 ? "名称未读到" : u.deviceNames;
                if (u.probeOnly) {
                    diary("单包探测完成", lastDiag);
                    emitState("探测完成", "单包探测 · 未建立会话");
                    reply(id, true, "K2 单包探测完成\n" + u.interfaceInfo
                            + "\n【探测模式】本次只发了一包取证，没有建立写入会话。"
                            + "\n要写入：把「传输通道」改回「自动（逐个探测）」，点断开再连接。"
                            + "\n\n" + lastDiag, null);
                    return;
                }
                diary("连接成功 · " + u.variantName(), lastDiag);
                emitState("已连接", u.interfaceInfo + " · " + idLine);
                reply(id, true, "K2 已连接\n" + u.interfaceInfo + "\n" + u.modeInfo
                        + "\n设备名称：" + idLine
                        + (u.identityMismatch ? "\n⚠ 名称区未见 K2，写入前请确认设备型号" : "")
                        + "\n\n" + lastDiag, null);
            } catch (K2Usb.OpenDeniedException e) {
                lastDiag = u.diag();
                diary("连接失败 · 系统未放行", lastDiag);
                try { u.close(); } catch (Exception ignored) { }
                closeQuietly();
                if (!reauthTried) {
                    reauthTried = true;
                    main.post(() -> {
                        emitState("等待授权", "系统没放行该设备，正在重新申请 USB 权限（等系统弹窗，最长 10 秒）");
                        requestPerm(id);
                    });
                    return;
                }
                String msg = "系统拒绝打开 K2（设备被占用或权限未真正下放）";
                emitState("未连接", msg);
                reply(id, false, lastDiag, msg + "\n" + occupyHint());
            } catch (K2Usb.NormalModeException e) {
                lastDiag = u.diag();
                diary("停在普通模式（需按 - 键进 DFU）", lastDiag);
                try { u.close(); } catch (Exception ignored) { }
                closeQuietly();
                String msg = e.getMessage();
                emitState("普通模式", msg);
                reply(id, false, lastDiag, msg);
            } catch (Exception e) {
                lastDiag = u.diag();
                diary("连接失败 · " + (e.getMessage() == null ? "未知错误" : e.getMessage()), lastDiag);
                try { u.close(); } catch (Exception ignored) { }
                closeQuietly();
                String msg = e.getMessage() == null ? "连接失败" : e.getMessage();
                emitState("未连接", msg);
                reply(id, false, lastDiag, msg);
            }
        });
    }

    private String occupyHint() {
        return "处理建议：\n"
                + "1) 关掉其它可能占用 USB 的程序（官方上位机、OTG 工具箱、K2 助手等），再点连接；\n"
                + "2) 拔掉 OTG 重新插，系统弹窗里选『K2 表盘工具』并勾选始终允许；\n"
                + "3) 系统弹窗里若只有『取消/用其他应用打开』，说明默认应用不是本 App，去系统设置-应用-默认应用里把 USB 设备默认方改为本 App；\n"
                + "4) 以上都不行，重启手机后先插 OTG、再从弹窗选本 App。";
    }

    private void requestPerm(final int id) {
        UsbDevice device = K2Usb.findK2(usbManager);
        if (device == null) {
            emitState("未连接", "设备已不在，请重新插 OTG");
            reply(id, false, null, "设备已拔出");
            return;
        }
        pendingId = id;
        final int token = ++permToken;
        main.postDelayed(() -> {
            if (token != permToken || pendingId != id) return;
            pendingId = -1;
            String msg = "系统没有回传 USB 授权结果（弹窗可能被拦截或没有真正弹出）";
            emitState("未连接", msg);
            reply(id, false, null, msg + "\n" + occupyHint());
        }, 10000);

        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(this, 0, intent, flags);
        try {
            usbManager.requestPermission(device, pi);
        } catch (Exception e) {
            pendingId = -1;
            reply(id, false, null, "发起授权失败：" + e.getMessage());
        }
    }

    private void closeQuietly() {
        proto = null;
        if (usb != null) {
            try { usb.close(); } catch (Exception ignored) { }
            usb = null;
        }
    }

    /* ---------- 读写 ---------- */

    private void doReadLayout(final int id) {
        readResource(id, K2Resource.LAYOUT);
    }

    private void doReadBackground(final int id) {
        readResource(id, K2Resource.BACKGROUND);
    }

    /** 读取事务：把地址、大小、耗时、速率一并回传，界面进度条才有东西可显示。 */
    private void readResource(final int id, final K2Resource res) {
        pool.execute(() -> {
            final long t0 = System.currentTimeMillis();
            String title = "读取" + res.label();
            try {
                requireConnected();
                emitReadInfo("start", res, 0, null);
                byte[] allocation = res.readAll(proto,
                        (stage, done, total) -> progress(id, stage, done, total), "读取" + res.label());
                byte[] payload = Arrays.copyOf(allocation, res.size);
                try { res.validate(payload); } catch (RuntimeException re) {
                    throw new IOException("读到的" + res.label() + "校验时程序出错：" + re);
                }
                long dt = System.currentTimeMillis() - t0;
                emitReadInfo("finish", res, dt, null);
                diary(title + " 成功", "  地址 0x" + String.format("%08X", res.address)
                        + "  读取 " + res.allocation() + "B  用时 " + dt + "ms\n"
                        + "  速率：" + rate(res.allocation(), dt) + "\n"
                        + "  SHA-256：" + K2Resource.sha256(payload) + "\n");
                reply(id, true, Base64.encodeToString(payload, Base64.NO_WRAP), null);
            } catch (Exception e) {
                long dt = System.currentTimeMillis() - t0;
                String msg = e.getMessage() == null ? "读取失败" : e.getMessage();
                if (e instanceof RuntimeException) msg = e.getClass().getSimpleName() + ": " + msg;
                emitReadInfo("fail", res, dt, msg);
                diary(title + " 失败", "  " + msg + "  用时 " + dt + "ms\n" + trace(e));
                reply(id, false, null, msg);
            }
        });
    }

    private void emitReadInfo(final String phase, final K2Resource res,
                              final long ms, final String err) {
        JSONObject o = new JSONObject();
        try {
            o.put("op", "read");
            o.put("phase", phase);
            o.put("label", res.label() + "（读取）");
            o.put("address", String.format("%08X", res.address));
            o.put("size", res.allocation());
            o.put("payload", res.size);
            o.put("sectors", res.sectors);
            o.put("block", 1024);
            o.put("mode", usb != null && usb.sessionReady ? "读通道已就绪" : "会话未建立");
            if (ms > 0) { o.put("elapsed", ms); o.put("rate", rate(res.allocation(), ms)); }
            if (err != null) o.put("error", err);
        } catch (Exception ignored) { }
        final String js = "window.onNativeWriteInfo&&window.onNativeWriteInfo(" + o.toString() + ")";
        main.post(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    /** 一键写入：参数 + 背景 在同一个会话里连续烧录，进度条合成一条走完。 */
    private void doWriteAll(final int id, final String picB64, final String bgB64, final String spB64) {
        pool.execute(() -> {
            final long t0 = System.currentTimeMillis();
            StringBuilder stages = new StringBuilder();
            final boolean withSp = spB64 != null && !spB64.isEmpty();
            final int parts = withSp ? 3 : 2;
            try {
                requireConnected();
                byte[] pic = Base64.decode(picB64, Base64.DEFAULT);
                byte[] bg = Base64.decode(bgB64, Base64.DEFAULT);
                byte[] sp = withSp ? Base64.decode(spB64, Base64.DEFAULT) : null;
                K2Resource.LAYOUT.validate(pic);
                K2Resource.BACKGROUND.validate(bg);
                if (withSp) K2Resource.STARTUP.validate(sp);
                if (usb == null || !usb.sessionReady) {
                    throw new IOException("会话未建立：先点连接，确认诊断里出现【建立会话】通过");
                }
                K2Resource.Progress cb = (stage, done, total) -> {
                    progress(id, stage, done, total);
                    if (total > 0 && done >= total) {
                        stages.append("    ").append(stage).append("：").append(total)
                                .append("（累计 ").append(System.currentTimeMillis() - t0).append("ms）\n");
                    }
                };
                // 整批共用一个会话：cmd23 会让设备重启退出烧录模式，只能最后调一次
                proto.command(3);
                proto.command(22);
                int part = 0;
                writePart(id, K2Resource.LAYOUT, pic, ++part, parts, cb, t0, true);
                writePart(id, K2Resource.BACKGROUND, bg, ++part, parts, cb, t0, true);
                if (withSp) writePart(id, K2Resource.STARTUP, sp, ++part, parts, cb, t0, true);
                cb.onProgress("结束", 0, 1);
                proto.command(23);
                cb.onProgress("结束", 1, 1);
                long dt = System.currentTimeMillis() - t0;
                diary("一键写入 成功", "  参数 " + pic.length + "B + 背景 " + bg.length + "B"
                        + (withSp ? " + 开机图 " + sp.length + "B" : "") + "\n"
                        + stages + "    总用时：" + dt + "ms\n");
                reply(id, true, "ok", null);
            } catch (Exception e) {
                long dt = System.currentTimeMillis() - t0;
                String msg = e.getMessage() == null ? "写入失败" : e.getMessage();
                if (e instanceof RuntimeException) {
                    msg = e.getClass().getSimpleName() + ": " + msg + "（程序内部错误）";
                }
                emitWriteInfo("fail", K2Resource.LAYOUT, 0, null, null, dt, msg, 0, parts);
                diary("一键写入 失败", "  错误：" + msg + "\n" + stages + "    用时：" + dt + "ms\n" + trace(e));
                reply(id, false, null, msg);
            }
        });
    }

    private void writePart(final int id, final K2Resource res, final byte[] payload,
                           final int part, final int parts, final K2Resource.Progress cb,
                           final long t0, final boolean batch) throws IOException {
        String sha = K2Resource.sha256(payload);
        emitWriteInfo("start", res, payload.length, sha, null, 0, null, part, parts);
        byte[] original = res.backup(proto, backupDir(), cb);
        byte[] image = K2Resource.merge(payload, original);
        String backupName = res.lastBackupFile == null ? "未落盘"
                : res.lastBackupFile.getName() + "（" + res.lastBackupFile.length() + "B）";
        emitWriteInfo("meta", res, image.length, sha, backupName, 0, null, part, parts);
        if (usb == null || !usb.sessionReady) {
            throw new IOException(res.label() + "：会话已断开，先点连接");
        }
        if (batch) {
            res.writeBody(proto, image, cb);
        } else {
            res.write(proto, image, cb);
        }
        emitWriteInfo("partDone", res, image.length, sha, backupName,
                System.currentTimeMillis() - t0, null, part, parts);
    }

    private void doWriteLayout(final int id, final String b64) {
        writeResource(id, K2Resource.LAYOUT, b64);
    }

    private void doWriteBackground(final int id, final String b64) {
        writeResource(id, K2Resource.BACKGROUND, b64);
    }

    /** 单独写入开机图案（235×235，110458 字节）。 */
    private void doWriteStartup(final int id, final String b64) {
        writeResource(id, K2Resource.STARTUP, b64);
    }

    /**
     * 统一写入事务：备份 → 擦除 → 写入 → 读回 → 结束。
     * 全程把阶段进度回传界面，并把参数、用时、速率、备份路径、结果写进日记。
     */
    private void writeResource(final int id, final K2Resource res, final String b64) {
        pool.execute(() -> {
            final long t0 = System.currentTimeMillis();
            final StringBuilder stages = new StringBuilder();
            K2Resource.Progress cb = (stage, done, total) -> {
                progress(id, stage, done, total);
                if (total > 0 && done >= total) {
                    stages.append("    ").append(stage).append("：").append(total)
                            .append("（累计 ").append(System.currentTimeMillis() - t0).append("ms）\n");
                }
            };
            String title = "写入" + res.label();
            try {
                requireConnected();
                byte[] payload = Base64.decode(b64, Base64.DEFAULT);
                res.validate(payload);
                emitWriteInfo("start", res, payload.length, K2Resource.sha256(payload), null, 0, null);

                byte[] original = res.backup(proto, backupDir(), cb);
                byte[] image = K2Resource.merge(payload, original);
                String sha = K2Resource.sha256(image);
                String backupName = res.lastBackupFile == null ? "未落盘"
                        : res.lastBackupFile.getName() + "（" + res.lastBackupFile.length() + "B）";
                emitWriteInfo("meta", res, image.length, sha, backupName, 0, null);
                diary(title + " 开始", header(res, payload.length, sha, backupName)
                        + "  时序：" + (usb != null && usb.skipCommand3 ? "跳过握手" : "标准 ACK")
                        + (usb != null && usb.noAck ? " + 纯推流" : "") + "\n");

                if (usb == null || !usb.sessionReady) {
                    throw new IOException("会话未建立：先点连接，确认诊断里出现【建立会话】通过");
                }

                res.write(proto, image, cb);
                long dt = System.currentTimeMillis() - t0;
                emitWriteInfo("finish", res, image.length, sha, backupName, dt, null);
                diary(title + " 成功", header(res, image.length, sha, backupName)
                        + stages + "    总用时：" + dt + "ms\n"
                        + "    速率：" + rate(image.length, dt) + "\n"
                        + "    读回校验：全部一致\n");
                reply(id, true, "ok", null);
            } catch (Exception e) {
                long dt = System.currentTimeMillis() - t0;
                String msg = e.getMessage() == null ? "写入失败" : e.getMessage();
                if (e instanceof RuntimeException) {
                    msg = e.getClass().getSimpleName() + ": " + msg + "（程序内部错误，设备未收到任何擦写命令）";
                }
                emitWriteInfo("fail", res, res.size, null, null, dt, msg);
                diary(title + " 失败", "  错误：" + msg + "\n"
                        + (stages.length() == 0 ? "    尚未开始擦写\n" : stages.toString())
                        + "    用时：" + dt + "ms\n" + trace(e));
                reply(id, false, null, msg);
            }
        });
    }

    private static String trace(Throwable e) {
        java.io.StringWriter sw = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(sw));
        String t = sw.toString();
        return t.length() > 1200 ? t.substring(0, 1200) + "…\n" : t;
    }

    private static String header(K2Resource res, int size, String sha, String backup) {
        return "  目标：" + res.label() + "  地址 0x" + String.format("%08X", res.address)
                + "  大小 " + size + "B  扇区 " + res.sectors + "×" + K2Resource.SECTOR + "B\n"
                + "  SHA-256：" + sha + "\n"
                + "  原扇区备份：" + backup + "\n";
    }

    private static String rate(int bytes, long ms) {
        if (ms <= 0) return "—";
        double kbs = bytes / 1024.0 / (ms / 1000.0);
        return String.format(java.util.Locale.US, "%.1f KB/s（%d B / %d ms）", kbs, bytes, ms);
    }

    /** 写事务的结构化信息，界面用来填参数面板。 */
    private void emitWriteInfo(final String phase, final K2Resource res, final int size,
                               final String sha, final String backup, final long ms, final String err) {
        emitWriteInfo(phase, res, size, sha, backup, ms, err, 0, 0);
    }

    private void emitWriteInfo(final String phase, final K2Resource res, final int size,
                               final String sha, final String backup, final long ms, final String err,
                               final int part, final int parts) {
        JSONObject o = new JSONObject();
        try {
            o.put("op", "write");
            o.put("phase", phase);
            o.put("label", res.label());
            o.put("address", String.format("%08X", res.address));
            o.put("size", size);
            o.put("sectors", res.sectors);
            o.put("block", 1024);
            o.put("chunk", 40);
            o.put("mode", (usb == null) ? "—"
                    : usb.noAck ? "纯推流（不等应答）"
                    : usb.optionalAck ? "握手 OK · 批次命令不回 ACK（以读回校验为准）"
                    : "标准 ACK 时序");
            if (sha != null) o.put("sha", sha);
            if (backup != null) o.put("backup", backup);
            if (ms > 0) { o.put("elapsed", ms); o.put("rate", rate(size, ms)); }
            if (err != null) o.put("error", err);
        } catch (Exception ignored) { }
        final String js = "window.onNativeWriteInfo&&window.onNativeWriteInfo(" + o.toString() + ")";
        main.post(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    private void requireConnected() throws IOException {
        if (proto == null) throw new IOException("设备未连接");
        if (usb != null && usb.probeOnly) {
            throw new IOException("当前是「单包探测」模式，只发了取证包、没有会话："
                    + "把传输通道改回「自动（逐个探测）」，断开再连接后就写入");
        }
        if (usb != null && usb.identityMismatch) {
            throw new IOException("设备名称区没有出现 K2（读到的是：" + usb.deviceNames
                    + "），已停止写入以免写错设备");
        }
    }

    /* ---------- 日记 ---------- */

    private static final long DIARY_LIMIT = 512 * 1024L;

    private File diaryFile() {
        return new File(getFilesDir(), "k2diary.log");
    }

    /** 每次连接 / 写入记一条：时间戳 + 标题 + 完整诊断，只追加、超限折半。 */
    private void diary(String title, String body) {
        try {
            File f = diaryFile();
            if (f.length() > DIARY_LIMIT) {
                byte[] all = readAllBytes(f);
                int keep = all.length / 2;
                java.io.FileOutputStream trunc = new java.io.FileOutputStream(f, false);
                try { trunc.write(all, all.length - keep, keep); } finally { trunc.close(); }
            }
            String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date());
            String entry = "\n===== " + ts + "  " + title + " =====\n"
                    + (body == null ? "" : body) + "\n";
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
            try { out.write(entry.getBytes("UTF-8")); out.getFD().sync(); } finally { out.close(); }
        } catch (Exception ignored) { }
    }

    private static byte[] readAllBytes(File f) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally { in.close(); }
    }

    /** 返回最近 entries 条日记。 */
    @JavascriptInterface
    public String diary(int entries) {
        try {
            File f = diaryFile();
            if (!f.exists()) return "";
            String all = new String(readAllBytes(f), "UTF-8");
            String[] parts = all.split("\\n===== ");
            int from = Math.max(1, parts.length - Math.max(1, entries));
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < parts.length; i++) {
                if (sb.length() > 0) sb.append("\n\n");
                sb.append("===== ").append(parts[i].trim());
            }
            return sb.toString();
        } catch (Exception e) {
            return "日记读取失败：" + e.getMessage();
        }
    }

    @JavascriptInterface
    public void clearDiary() {
        try { new java.io.FileOutputStream(diaryFile(), false).close(); } catch (Exception ignored) { }
    }

    private File backupDir() {
        File base = getExternalFilesDir(null);
        if (base == null) base = getFilesDir();
        return new File(base, "k2backup");
    }

    /* ---------- JS 回调 ---------- */

    private void reply(final int id, final boolean ok, final String payload, final String err) {
        if (id <= 0) return;
        final String js = "window.onNativeResult(" + id + "," + ok + ","
                + JSONObject.quote(payload == null ? "" : payload) + ","
                + JSONObject.quote(err == null ? "" : err) + ")";
        main.post(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    private String lastProgressStage = "";

    private void progress(int id, String stage, int done, int total) {
        long now = System.currentTimeMillis();
        boolean stageChanged = !stage.equals(lastProgressStage);
        if (!stageChanged && now - lastProgressAt < 120 && done < total) return;
        lastProgressAt = now;
        lastProgressStage = stage;
        final String js = "window.onNativeProgress(" + id + ","
                + JSONObject.quote(stage) + "," + done + "," + total + ")";
        main.post(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    private void emitState(final String state, final String desc) {
        final String js = "window.onNativeState(" + JSONObject.quote(state) + ","
                + JSONObject.quote(desc == null ? "" : desc) + ")";
        main.post(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    private void toastMsg(final String msg) {
        main.post(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }

    /* ---------- JS 接口 ---------- */

    public class Bridge {

        @JavascriptInterface
        public void connect(final int id) {
            main.post(() -> startConnect(id));
        }

        @JavascriptInterface
        public void rebuildSession(final int id) {
            pool.execute(() -> {
                try {
                    if (usb == null) throw new IOException("设备未连接，先点连接");
                    String note = usb.rebuildSession();
                    if (proto != null) {
                        proto.skipCommand3 = true;
                        proto.noAck = usb.noAck;
                        proto.optionalAck = usb.optionalAck;
                    }
                    lastDiag = usb.diag();
                    diary("重建会话 · " + note, lastDiag);
                    emitState("已连接", "会话重建：" + note);
                    reply(id, true, note, null);
                } catch (Exception e) {
                    lastDiag = usb == null ? lastDiag : usb.diag();
                    diary("重建会话失败 · " + (e.getMessage() == null ? "未知" : e.getMessage()), lastDiag);
                    reply(id, false, null, e.getMessage() == null ? "重建会话失败" : e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void disconnect(int id) {
            closeQuietly();
            emitState("未连接", "已断开");
            reply(id, true, "ok", null);
        }

        @JavascriptInterface
        public void readLayout(int id) {
            doReadLayout(id);
        }

        @JavascriptInterface
        public void readBackground(int id) {
            doReadBackground(id);
        }

        @JavascriptInterface
        public void writeLayout(int id, String b64) {
            doWriteLayout(id, b64);
        }

        @JavascriptInterface
        public void writeAll(int id, String picB64, String bgB64, String spB64) {
            doWriteAll(id, picB64, bgB64, spB64);
        }

        @JavascriptInterface
        public void writeStartup(int id, String b64) {
            doWriteStartup(id, b64);
        }

        @JavascriptInterface
        public void writeBackground(int id, String b64) {
            doWriteBackground(id, b64);
        }

        @JavascriptInterface
        public String version() {
            return APP_VERSION;
        }

        @JavascriptInterface
        public void setOptions(int mode, int prefix) {
            optMode = mode;
            optPrefix = prefix;
        }

        @JavascriptInterface
        public String usbProbe() {
            return "以下只证明系统枚举到了设备并给了权限，不代表固件会接受写入。\n"
                    + "写数据必须先按住减号键进 DFU。\n\n"
                    + K2Usb.listDevices(usbManager);
        }

        @JavascriptInterface
        public String diagnostic() {
            return lastDiag == null ? "" : lastDiag;
        }

        @JavascriptInterface
        public boolean attachPending() {
            boolean v = autoConnect;
            autoConnect = false;
            return v;
        }

        @JavascriptInterface
        public void toast(String msg) {
            toastMsg(msg);
        }
    }
}
