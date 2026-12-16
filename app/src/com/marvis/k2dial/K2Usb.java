package com.marvis.k2dial;

import android.hardware.usb.UsbConfiguration;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.usb.UsbRequest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 安卓 USB 访问层（0.21.0）。
 *
 * 0.21.0 的判据来自官方 K2Picture 1.1 的静态分析：
 *   - 官方走 Windows 的 HidD_SetOutputReport / WriteFile，缓冲区 65 字节，首字节是报告 ID 0。
 *     报告 ID 属于主机侧 HID 栈，不落到总线，设备实际收到的是 64 字节。
 *   - 官方从不发 SET_IDLE / SET_PROTOCOL / GET_REPORT，也不做"未 claim 先写"这类探测。
 *
 * 因此本层只保留一条写通道：claim 后向中断 OUT 端点直发 64 字节裸帧。
 * 任何 65 字节写法、任何 HID 类控制请求、任何"先探一包"都会把端点带进挂起状态，
 * 而挂起后主机侧拿不到任何可用信息（0.13~0.20 八版反复踩同一个坑）。
 */
public class K2Usb implements K2Protocol.Transport, K2Protocol.EndpointReset, AutoCloseable {

    public static final int VID = 0x0716;
    public static final int PID = 0x5060;

    /** 通道枚举仅保留常量，兼容旧界面参数。 */
    public static final int AUTO = 0;
    public static final int EP_BULK = 1;
    public static final int EP_REQUEST = 2;
    public static final int SET_REPORT_OUT = 3;
    public static final int SET_REPORT_FEATURE = 4;
    public static final int VENDOR_OUT = 5;
    public static final int DFU_DNLOAD = 6;
    public static final int SCAN = 7;

    private static final int CTRL_TIMEOUT = 500;
    private static final int WRITE_TIMEOUT = 1500;
    private static final int READ_TIMEOUT = 300;
    private static final int HANDSHAKE_WAIT = 1000;

    /** 名称区：三个 NUL 结尾的 UTF-8 字符串，用于写前身份核对。 */
    private static final long NAME_ADDRESS = 0x08001400L;

    public static class OpenDeniedException extends IOException {
        public OpenDeniedException(String message) { super(message); }
    }

    /** 设备在跑普通模式（正在测电流/电压），固件只上报遥测，不接收任何写入。 */
    public static class NormalModeException extends IOException {
        NormalModeException(String m) { super(m); }
    }

    public interface Progress {
        void onStep(String stage, int done, int total);
    }

    private UsbDeviceConnection conn;
    private UsbInterface usbInterface;
    private UsbEndpoint epIn;
    private UsbEndpoint epOut;

    private final StringBuilder diag = new StringBuilder();

    public String interfaceInfo = "";
    public String modeInfo = "";
    public String deviceNames = "";
    /** 名称区读过、且明确不是 K2 时为 true；读不到时为 false（只告警，不阻断）。 */
    public boolean identityMismatch = false;

    /** 界面「传输通道 / 帧格式」下拉：单次连接只测一种组合，绝不自动回退。 */
    public int forcedMode = AUTO;
    public int forcedPrefix = -1;
    private int channel = AUTO;
    private int prefixMode = 0;

    public String diag() { return diag.toString(); }

    /** 不拔线重来一次会话：清端点后重跑握手，成功则恢复可写状态。 */
    public String rebuildSession() throws IOException {
        if (conn == null) throw new IOException("设备未连接");
        sessionReady = false;
        probeOnly = false;
        diag.append("\n【重建会话】\n");
        handshakeOnce();
        return sessionNote;
    }

    /* ---------------- 设备发现 ---------------- */

    public static UsbDevice findK2(UsbManager manager) {
        for (UsbDevice d : manager.getDeviceList().values()) {
            if (d.getVendorId() == VID && d.getProductId() == PID) return d;
        }
        return null;
    }

    public static String listDevices(UsbManager manager) {
        if (manager == null) return "UsbManager 不可用";
        java.util.Map<String, UsbDevice> all = manager.getDeviceList();
        if (all == null || all.isEmpty()) return "USB 设备列表为空（未插入或 OTG 未开启）";
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (UsbDevice d : all.values()) {
            i++;
            sb.append(i).append(". ")
                    .append(String.format("%04X:%04X", d.getVendorId(), d.getProductId()))
                    .append("  ").append(d.getDeviceName())
                    .append("  hasPermission=").append(manager.hasPermission(d));
            if (d.getVendorId() == VID && d.getProductId() == PID) sb.append("  ← K2");
            for (int k = 0; k < d.getInterfaceCount(); k++) {
                UsbInterface it = d.getInterface(k);
                sb.append("\n   接口").append(it.getId())
                        .append(" 类=").append(it.getInterfaceClass())
                        .append(" 端点=").append(it.getEndpointCount());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    public static String describe(UsbDevice d) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%04X:%04X", d.getVendorId(), d.getProductId()));
        sb.append("  ").append(d.getDeviceName());
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface it = d.getInterface(i);
            sb.append("\n  接口 ").append(it.getId()).append(" 类=").append(it.getInterfaceClass())
                    .append(" 子类=").append(it.getInterfaceSubclass())
                    .append(" 协议=").append(it.getInterfaceProtocol());
            for (int j = 0; j < it.getEndpointCount(); j++) {
                UsbEndpoint ep = it.getEndpoint(j);
                sb.append("\n    端点 0x").append(String.format("%02X", ep.getAddress()))
                        .append(ep.getDirection() == UsbConstants.USB_DIR_IN ? " IN" : " OUT")
                        .append(" 类型=").append(ep.getType())
                        .append(" 包=").append(ep.getMaxPacketSize());
            }
        }
        return sb.toString();
    }

    /** 只挑「有 OUT 端点」的接口，HID 类优先；没有 OUT 端点的接口对写入毫无用处。 */
    private static List<UsbInterface> writable(UsbDevice d) {
        List<UsbInterface> hid = new ArrayList<>();
        List<UsbInterface> other = new ArrayList<>();
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface it = d.getInterface(i);
            if (outEndpoint(it) == null) continue;
            if (it.getInterfaceClass() == UsbConstants.USB_CLASS_HID) hid.add(it);
            else other.add(it);
        }
        List<UsbInterface> all = new ArrayList<>();
        all.addAll(hid);
        all.addAll(other);
        return all;
    }

    private static UsbEndpoint outEndpoint(UsbInterface it) {
        for (int i = 0; i < it.getEndpointCount(); i++) {
            UsbEndpoint ep = it.getEndpoint(i);
            if (ep.getDirection() == UsbConstants.USB_DIR_OUT) return ep;
        }
        return null;
    }

    /* ---------------- 连接与握手 ---------------- */

    public void connect(UsbManager manager, UsbDevice d, int forcedMode, int forcedPrefix) throws IOException {
        connect(manager, d, forcedMode, forcedPrefix, null);
    }

    public void connect(UsbManager manager, UsbDevice d, int forcedMode, int forcedPrefix,
                        Progress progress) throws IOException {
        this.forcedMode = forcedMode;
        this.forcedPrefix = forcedPrefix;
        this.channel = forcedMode;
        this.prefixMode = forcedPrefix < 0 ? 0 : forcedPrefix;
        // 自动 = 官方 HidD_SetOutputReport 在「无报告 ID」设备上的等价写法：
        // bmRequestType 0x21 / SET_REPORT / wValue 0x0200 / wLength 64。
        this.channel = forcedMode == AUTO ? SET_REPORT_OUT : forcedMode;
        diag.setLength(0);
        diag.append("K2Dial 0.21.23 · 一键写入版\n");
        diag.append("设备 ").append(String.format("%04X:%04X", d.getVendorId(), d.getProductId()))
                .append(" ").append(d.getDeviceName()).append('\n');
        diag.append("hasPermission=").append(manager.hasPermission(d)).append('\n');
        diag.append("描述符：\n").append(describe(d)).append('\n');

        conn = manager.openDevice(d);
        if (conn == null) {
            diag.append("openDevice 返回 null（权限未下放 / 已被其它程序占用）\n");
            diag.append("设备列表：\n").append(listDevices(manager)).append('\n');
            throw new OpenDeniedException("系统没有放行该 USB 设备");
        }

        // 拿到 fd 之后立刻取证 + 显式配置：端点不存在时，任何端点传输和类请求
        // 都会在 1~3ms 内返回 -1，而标准 GET_DESCRIPTOR 依然正常——这正是当前日志的样子。
        diag.append("fd=").append(conn.getFileDescriptor())
                .append("  配置数=").append(d.getConfigurationCount()).append('\n');
        dumpRawDescriptors();
        ensureConfigured(d);
        diag.append("配置后 EP0 复查(GET_DESCRIPTOR device)=").append(ep0SelfTest()).append('\n');

        List<UsbInterface> list = writable(d);
        if (list.isEmpty()) {
            close();
            diag.append("没有任何带 OUT 端点的接口\n");
            throw new IOException("设备没有可写接口：请确认已按住减号键进 DFU 后重新插上");
        }
        step(progress, "claim 接口", 0, 7);

        UsbInterface target = null;
        for (UsbInterface it : list) {
            boolean claimed;
            try {
                claimed = conn.claimInterface(it, false);
            } catch (Exception e) {
                claimed = false;
            }
            if (!claimed) {
                try { claimed = conn.claimInterface(it, true); } catch (Exception e) { claimed = false; }
            }
            diag.append("→ 接口 ").append(it.getId()).append(" 类=").append(it.getInterfaceClass())
                    .append(" claim=").append(claimed).append('\n');
            if (!claimed) continue;
            target = it;
            break;
        }
        if (target == null) {
            close();
            throw new IOException("接口全部 claim 失败：设备被其它应用（多半是系统 HID 或官方上位机）占用");
        }
        usbInterface = target;
        boolean si = false;
        try { si = conn.setInterface(target); } catch (Exception e) { diag.append("  setInterface 异常：").append(e).append('\n'); }
        diag.append("  setInterface(").append(target.getId()).append(")=").append(si).append('\n');
        pickEndpoints(target);
        interfaceInfo = "接口 " + target.getId() + " 类=" + target.getInterfaceClass()
                + " IN=" + epDesc(epIn) + " OUT=" + epDesc(epOut);
        diag.append("  端点：").append(interfaceInfo).append('\n');
        diag.append("  端点 halt：IN=").append(endpointHalt(epIn == null ? 0x81 : epIn.getAddress()))
                .append(" OUT=").append(endpointHalt(epOut == null ? 0x01 : epOut.getAddress()))
                .append('\n');
        step(progress, "读取报告描述符", 1, 7);
        readReportDescriptor();
        step(progress, "判定运行模式", 2, 7);

        if (forcedMode >= 20 && forcedMode <= 24) {
            int[] codes = {3, 0x16, 0x05, 0x04, 0x17};
            channel = EP_BULK;
            prefixMode = 0;
            probeOnly = true;
            singleProbe(codes[forcedMode - 20]);
            modeInfo = "单包探测";
            step(progress, "就绪", 7, 7);
            return;
        }

        boolean scanMode = forcedMode == SCAN;

        int telemetry = probeTelemetry();
        if (telemetry >= 3) {
            close();
            throw new NormalModeException(
                    "当前是普通模式（设备在测电流/电压，只上报数据）：请按住 K2 的减号键不放，"
                            + "再把 OTG 插到 K2 的 HID 口进 DFU，然后重新点连接");
        }
        step(progress, "解析通道", 3, 7);
        if (forcedMode == AUTO || scanMode) resolveChannel();
        step(progress, "首包握手", 4, 7);

        // 0.18.0 唯一那次写入成功，发生在 claim 之后、任何控制请求之前。
        // 所以首包必须是这个会话里的第一个动作，取证全部挪到它后面。
        // 身份核对必须放在握手之前：本机固件在 cmd3 之后拒绝任何单发读（cmd 0x0A），
        // 被拒即把 OUT 端点挂起，后面所有写入会瞬间 -1 —— 这就是长期写不进去的根因。
        step(progress, "核对设备身份", 5, 7);
        verifyIdentity();

        modeInfo = variantName();
        boolean autoResolved = forcedMode == AUTO || scanMode;
        try {
            handshakeOnce();
        } catch (IOException first) {
            if (autoResolved) throw first;
            diag.append("\n首包在「").append(variantName()).append("」上失败，自动转入全通道解析\n");
            if (resolveChannel()) {
                diag.append("  改用「").append(variantName()).append("」重试首包\n");
                modeInfo = variantName();
                handshakeOnce();
            } else {
                throw first;
            }
        }
        step(progress, "就绪", 7, 7);
    }

    /* ---------------- 自动通道解析 ---------------- */

    /** 发一包「版本查询」，返回 true 表示设备给了应答（这条路真的通）。 */
    private boolean tryChannel(int ch, int pf, int readWinMs, StringBuilder out) {
        int oldCh = channel, oldPf = prefixMode;
        channel = ch;
        prefixMode = pf;
        clearOut();
        String label = chName(ch) + (pf == 1 ? "·65B(ID0+帧)" : "·64B裸帧");
        byte[] ver = K2Protocol.buildFrame(10, new byte[]{0x00, 0x40, 0x00, 0x08, 0x01}, false, 0L);
        try {
            long t = System.currentTimeMillis();
            write(ver);
            long w = System.currentTimeMillis() - t;
            if (epIn == null) {
                out.append("  · ").append(label).append(" 写入").append(w).append("ms（无 IN 端点）\n");
                return false;
            }
            byte[] in = new byte[64];
            long t2 = System.currentTimeMillis();
            int r = conn.bulkTransfer(epIn, in, in.length, readWinMs);
            long rms = System.currentTimeMillis() - t2;
            if (r >= 11 && (in[8] & 0xFF) == 0x0A) {
                int v = in[10] & 0xFF;
                out.append("  ✓ ").append(label).append(" 写入").append(w).append("ms / 回包")
                        .append(rms).append("ms / 版本 ").append(v >> 4).append('.').append(v & 0x0F)
                        .append("  ← 选用这条\n");
                return true;
            }
            out.append("  · ").append(label).append(" 写入").append(w).append("ms / 回包 n=").append(r);
            if (r > 0) out.append("  ").append(hexBytes(in, r));
            out.append("（设备收但没应答）\n");
        } catch (Exception e) {
            out.append("  ✗ ").append(label).append(' ').append(e.getMessage() == null ? "失败" : e.getMessage()).append('\n');
        } finally {
            channel = oldCh;
            prefixMode = oldPf;
        }
        clearHalt(epOut == null ? 0x01 : epOut.getAddress());
        nap(60);
        return false;
    }

    /**
     * 单包探测：先用版本读确认链路，再只发一个命令，把结果原样记下来。
     * 本设备写命令一旦被 STALL，端点就锁死到拔插为止，所以一次连接只能测一包。
     */
    private void singleProbe(int code) {
        String name;
        switch (code) {
            case 3: name = "握手 cmd3"; break;
            case 0x16: name = "重置日志状态 cmd0x16"; break;
            case 0x05: name = "开批次 cmd5"; break;
            case 0x04: name = "关批次 cmd4"; break;
            case 0x17: name = "结束会话 cmd0x17"; break;
            default: name = "cmd" + code; break;
        }
        diag.append("\n【单包探测 · ").append(name).append("】\n");
        diag.append("  先用版本读确认链路：\n");
        if (!shortRead(0x08004000L, 1, "版本 0x08004000×1")) {
            int tele = probeTelemetry();
            if (tele >= 3) {
                diag.append("  → 设备在回遥测数据（").append(tele)
                        .append(" 条）：说明现在处于普通模式，没进 DFU。\n"
                                + "    拔掉 OTG，等十几秒让电子开关彻底断电，按住「-」键不放再插 OTG，\n"
                                + "    屏幕出现 DFU 字样后重新点连接。\n");
            } else {
                diag.append("  → 无遥测、也无应答：DFU 引导程序没醒。\n"
                        + "    同样按上面步骤重新进 DFU（必须无电时按住「-」再上电，通电后再按无效）。\n");
            }
            return;
        }
        clearOut();
        long t = System.currentTimeMillis();
        try {
            write(K2Protocol.buildFrame(code, null, false, 0L));
            diag.append("  ✓ ").append(name).append(" 写入成功，用时 ")
                    .append(System.currentTimeMillis() - t).append("ms（这包真的上线了）\n");
            byte[] in = new byte[64];
            int r = epIn == null ? -1 : conn.bulkTransfer(epIn, in, in.length, 1000);
            diag.append("    回包 n=").append(r);
            if (r > 0) diag.append("  ").append(hexBytes(in, r));
            diag.append('\n');
        } catch (IOException e) {
            diag.append("  ✗ ").append(name).append(" 被拒：").append(e.getMessage()).append("\n");
            diag.append("    → 该命令在 6.0 引导程序上不受支持，端点已锁死，需拔插后再试别的\n");
        }
    }

    /**
     * 发一包短读（cmd 0x0A）并等回包。
     * 一次连接里第一包常常因为上一轮留下的端点状态而超时，所以这里自带 3 次重试：
     * 每次先无条件清 halt，失败后退 150ms 再来，第 3 次换另一种帧前缀。
     */
    private boolean shortRead(long addr, int len, String label) {
        byte[] f = K2Protocol.buildFrame(10, new byte[]{
                (byte) addr, (byte) (addr >> 8), (byte) (addr >> 16), (byte) (addr >> 24), (byte) len
        }, false, 0L);
        if (epIn == null) return false;
        byte[] in = new byte[64];
        for (int attempt = 1; attempt <= 3; attempt++) {
            int oldPf = prefixMode;
            if (attempt == 3) prefixMode = 1 - oldPf;   // 第 3 次换前缀试
            clearOut();
            long t = System.currentTimeMillis();
            int r = -1;
            try {
                write(f);
                r = conn.bulkTransfer(epIn, in, in.length, 700);
            } catch (IOException e) {
                diag.append("  · ").append(label).append(" 第").append(attempt)
                        .append("次写入失败：").append(e.getMessage()).append('\n');
            } finally {
                prefixMode = oldPf;
            }
            long ms = System.currentTimeMillis() - t;
            if (r > 0) {
                diag.append("  · ").append(label).append(" 回包 n=").append(r)
                        .append(" (").append(ms).append("ms)");
                if (attempt > 1) diag.append("  ← 第").append(attempt).append("次才通");
                diag.append("  ").append(hexBytes(in, r)).append('\n');
                return true;
            }
            diag.append("  · ").append(label).append(" 第").append(attempt).append("次回包 n=")
                    .append(r).append(" (").append(ms).append("ms)\n");
            nap(150);
        }
        diag.append("  → 连续 3 次都没有应答\n");
        return false;
    }

    /** AUTO 模式：五条通道 × 64/65 字节两种前缀，挨个发版本查询，谁应答就定死谁。 */
    private boolean resolveChannel() {
        StringBuilder out = new StringBuilder();
        int[] chans = {EP_BULK, EP_REQUEST, SET_REPORT_OUT, SET_REPORT_FEATURE, VENDOR_OUT};
        for (int ch : chans) {
            for (int pf = 0; pf <= 1; pf++) {
                if (tryChannel(ch, pf, 400, out)) {
                    channel = ch;
                    prefixMode = pf;
                    diag.append(out);
                    modeInfo = variantName() + (prefixMode == 1 ? "（65B）" : "（64B）");
                    // 社区工具在版本查询之后还会读一包信息区，随后才发握手；
                    // 引导程序的取数状态机可能是按这个顺序走的，照抄一遍。
                    shortRead(0x080030FAL, 6, "读信息区 0x080030FA×6");
                    shortRead(0x08001400L, 16, "读名称区 0x08001400×16");
                    return true;
                }
            }
        }
        diag.append(out);
        diag.append("  → 十种组合全部无应答，退回默认 SET_REPORT 输出 64B 再试一次\n");
        channel = SET_REPORT_OUT;
        prefixMode = 0;
        modeInfo = "SET_REPORT 输出报告（兜底）";
        return false;
    }

    /* ---------------- 全通道扫描 ---------------- */

    private static String hexBytes(byte[] b, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n && i < 64; i++) {
            sb.append(hex2(b[i]));
            if (i + 1 < n && i < 63) sb.append(' ');
        }
        return sb.toString();
    }

    private static void nap(int ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private static String chName(int ch) {
        switch (ch) {
            case SET_REPORT_OUT: return "SET_REPORT 输出 64B";
            case SET_REPORT_FEATURE: return "SET_REPORT 特性 64B";
            case VENDOR_OUT: return "厂商控制请求 64B";
            case EP_REQUEST: return "OUT 端点 UsbRequest";
            default: return "OUT 端点 bulkTransfer";
        }
    }

    /**
     * 一次连接把所有可能写通道都试一遍，并且每个通道都发「版本查询」这个
     * 社区刷机工具验证过的首包（cmd 0x0A 读 0x08004000 1 字节），
     * 写成不成功都能从回包里判出设备到底认不认这条路。
     */
    private String probeMatrix() {
        StringBuilder sb = new StringBuilder();
        if (conn == null) return "设备未连接\n";
        int iface = usbInterface != null ? usbInterface.getId() : 0;
        byte[] tmp = new byte[64];
        long t0;
        int n;

        sb.append("① 类请求画像（纯探测，不带业务数据）\n");
        t0 = System.currentTimeMillis();
        n = conn.controlTransfer(0xA1, 0x01, 0x0100, iface, tmp, 64, CTRL_TIMEOUT);
        sb.append("  GET_REPORT 输入64B：n=").append(n).append(' ').append(System.currentTimeMillis() - t0).append("ms")
                .append(n > 0 ? "  数据 " + hexBytes(tmp, n) : "  （当前没有待读输入报告）").append('\n');
        t0 = System.currentTimeMillis();
        n = conn.controlTransfer(0xA1, 0x01, 0x0300, iface, tmp, 64, CTRL_TIMEOUT);
        sb.append("  GET_REPORT 特性64B：n=").append(n).append(' ').append(System.currentTimeMillis() - t0).append("ms")
                .append(n > 0 ? "  数据 " + hexBytes(tmp, n) : "").append('\n');
        t0 = System.currentTimeMillis();
        n = conn.controlTransfer(0x21, 0x0A, 0x0000, iface, null, 0, CTRL_TIMEOUT);
        sb.append("  SET_IDLE：n=").append(n).append(' ').append(System.currentTimeMillis() - t0).append("ms\n");
        t0 = System.currentTimeMillis();
        n = conn.controlTransfer(0x21, 0x0B, 0x0000, iface, null, 0, CTRL_TIMEOUT);
        sb.append("  SET_PROTOCOL：n=").append(n).append(' ').append(System.currentTimeMillis() - t0).append("ms\n");
        sb.append("  判读：只要出现 -1，说明该 HID 类请求被设备 STALL，这条控制通道不可用\n\n");

        sb.append("② 逐通道：发「版本查询」首包并等回包（1200ms）\n");
        byte[] ver = K2Protocol.buildFrame(10, new byte[]{0x00, 0x40, 0x00, 0x08, 0x01}, false);
        int[] chans = {SET_REPORT_OUT, EP_BULK, EP_REQUEST, SET_REPORT_FEATURE, VENDOR_OUT};
        for (int ch : chans) {
            int old = channel;
            channel = ch;
            sb.append("  · ").append(chName(ch)).append("：");
            try {
                long t = System.currentTimeMillis();
                write(ver);
                sb.append("写入成功 ").append(System.currentTimeMillis() - t).append("ms");
                if (epIn != null) {
                    byte[] in = new byte[64];
                    long t2 = System.currentTimeMillis();
                    int r = conn.bulkTransfer(epIn, in, in.length, 1200);
                    sb.append("；回包 n=").append(r).append(" (").append(System.currentTimeMillis() - t2).append("ms)");
                    if (r > 0) {
                        sb.append("  ").append(hexBytes(in, r));
                        if (r >= 11 && (in[8] & 0xFF) == 0x0A && (in[9] & 0xFF) >= 0x01) {
                            int v = in[10] & 0xFF;
                            sb.append("\n      → 版本 ").append(v >> 4).append('.').append(v & 0x0F)
                                    .append("：这条路通了，设备在 DFU 且能应答");
                        }
                    } else if (r == 0) {
                        sb.append("  （设备收到但没回）");
                    }
                }
            } catch (Exception e) {
                sb.append(e.getMessage() == null ? "失败" : e.getMessage());
            }
            channel = old;
            clearHalt(epOut == null ? 0x01 : epOut.getAddress());
            nap(80);
            sb.append('\n');
        }
        sb.append("  判读：任何一行出现「写入成功」→ 那条通道就是官方走的那条；\n"
                + "       全部 -1 → 设备在 DFU 但拒绝一切写入，只能靠电脑端抓官方包定案\n");
        return sb.toString();
    }

    private static String epDesc(UsbEndpoint ep) {
        if (ep == null) return "无";
        return "0x" + String.format("%02X", ep.getAddress()) + "/" + ep.getMaxPacketSize()
                + "/类型" + ep.getType();
    }

    private void step(Progress p, String stage, int done, int total) {
        if (p != null) p.onStep(stage, done, total);
    }

    private void pickEndpoints(UsbInterface it) {
        epIn = null;
        epOut = null;
        for (int i = 0; i < it.getEndpointCount(); i++) {
            UsbEndpoint ep = it.getEndpoint(i);
            if (ep.getDirection() == UsbConstants.USB_DIR_IN && epIn == null) epIn = ep;
            if (ep.getDirection() == UsbConstants.USB_DIR_OUT && epOut == null) epOut = ep;
        }
    }

    /**
     * 只读 400ms 数 0x1A 遥测帧。
     * 返回 -1 表示读路径不可用（此时不能据此判定 DFU），否则返回帧数。
     */
    private int probeTelemetry() {
        if (epIn == null) {
            diag.append("  无 IN 端点，跳过模式判定\n");
            return -1;
        }
        int seen = 0;
        int errors = 0;
        long end = System.currentTimeMillis() + 400;
        while (System.currentTimeMillis() < end) {
            byte[] raw;
            try {
                raw = read(120);
            } catch (IOException e) {
                errors++;
                break;
            }
            if (raw == null) continue;
            if (raw.length == K2Protocol.FRAME_SIZE + 1 && raw[0] == 0) {
                byte[] t = new byte[K2Protocol.FRAME_SIZE];
                System.arraycopy(raw, 1, t, 0, K2Protocol.FRAME_SIZE);
                raw = t;
            }
            if (raw.length != K2Protocol.FRAME_SIZE) continue;
            try {
                if (K2Protocol.parseFrame(raw).command == 0x1A) seen++;
            } catch (Exception ignored) { }
        }
        if (errors > 0) {
            diag.append("  遥测读取失败 ").append(errors).append(" 次：读路径不可用，不能据此判定 DFU\n");
            return -1;
        }
        diag.append("  遥测帧 0x1A：").append(seen).append(" 帧/400ms")
                .append(seen == 0 ? "（读端点无数据、无错误：符合 DFU，但也不能排除读路径不通）" : "")
                .append('\n');
        return seen;
    }

    /**
     * 一包定生死：只发一帧合法握手（命令 3），1s 内等 ACK 2。
     * 失败不重发——设备解析失败后会把端点挂起，重发只会让日志更难读。
     */
    /** 发一条「等 ACK」的命令，返回是否拿到 ACK 2；写入失败也返回 false 但会记原因。 */
    private boolean tryCommandAck(int cmd, byte[] payload, long tick, boolean rep,
                                  int waitMs, String tag) {
        K2Protocol p = new K2Protocol(this, waitMs);
        clearOut();
        try {
            write(K2Protocol.buildFrame(cmd, payload, rep, tick));
        } catch (IOException e) {
            diag.append("  ✗ ").append(tag).append(" 写入失败：").append(e.getMessage()).append('\n');
            return false;
        }
        try {
            p.awaitCommand(2, waitMs);
            diag.append("  ✓ ").append(tag).append(" 收到 ACK 2\n");
            return true;
        } catch (IOException e) {
            diag.append("  · ").append(tag).append(" 已写出，但 ").append(waitMs).append("ms 内无 ACK\n");
            return false;
        }
    }

    private boolean linkAlive = false;
    public boolean optionalAck = false;
    public boolean probeOnly = false;
    public boolean sessionReady = false;
    public boolean skipCommand3 = false;
    public boolean noAck = false;
    public String sessionNote = "";

    /** 发一个空负载命令，waitMs>0 时等 ACK 2。 */
    private boolean tryCommand(int code, String label, int waitMs) {
        clearOut();
        long t = System.currentTimeMillis();
        try {
            write(K2Protocol.buildFrame(code, null, false, 0L));
            long w = System.currentTimeMillis() - t;
            if (waitMs <= 0) {
                diag.append("  ✓ ").append(label).append(" 已上线 ").append(w).append("ms\n");
                return true;
            }
            K2Protocol q = new K2Protocol(this, waitMs);
            try {
                q.awaitCommand(2, waitMs);
                diag.append("  ✓ ").append(label).append(" 写入 ").append(w).append("ms，收到 ACK 2\n");
                return true;
            } catch (IOException e) {
                diag.append("  · ").append(label).append(" 已上线 ").append(w).append("ms，但 ").append(waitMs)
                        .append("ms 内没 ACK\n");
                return false;
            }
        } catch (IOException e) {
            diag.append("  ✗ ").append(label).append(" 被拒：").append(e.getMessage()).append('\n');
            return false;
        }
    }

    /**
     * 建立会话：先按社区工具发 cmd3 握手；6.0 固件不吃握手时，
     * 退回「cmd0x16 破冰 → cmd5 开批次 → cmd4 关批次」，并把 cmd3 标为跳过。
     */
    private void handshakeOnce() throws IOException {
        diag.append("\n【建立会话】\n");
        linkAlive = shortRead(0x08004000L, 1, "版本 0x08004000×1");

        if (!linkAlive) {
            throw new IOException(sessionNote = "版本读连续失败：设备没有应答。"
                    + "请确认屏幕仍是 DFU，然后拔掉 OTG 重新进 DFU 再连接");
        }
        boolean ok3 = false;
        for (int i = 0; i < 2 && !ok3; i++) {
            boolean rep = i == 1;
            clearOut();
            long t = System.currentTimeMillis();
            try {
                write(K2Protocol.buildFrame(3, null, rep, 0L));
            } catch (IOException e) {
                diag.append("  ✗ 握手 cmd3（reply=").append(rep ? 1 : 0).append("）写不进去：")
                        .append(e.getMessage()).append('\n');
                if (i == 0) {
                    throw new IOException(sessionNote = "OUT 端点已被设备挂起（上一包被 STALL 后清不掉）："
                            + "拔掉 OTG，等十几秒让电子开关彻底断电，按住「-」键不放再插 OTG，"
                            + "屏幕出现 DFU 后重新点连接");
                }
                continue;
            }
            long w = System.currentTimeMillis() - t;
            byte[] in = new byte[64];
            for (int k = 0; k < 3 && epIn != null; k++) {
                int r = conn.bulkTransfer(epIn, in, in.length, 800);
                if (r <= 0) break;
                try {
                    K2Protocol.Packet pk = K2Protocol.parseFrame(in);
                    if (pk.command == 2) {
                        ok3 = true;
                        String ver = pk.payload.length > 0
                                ? ((pk.payload[0] & 0xFF) >> 4) + "." + ((pk.payload[0] & 0x0F)) : "未带";
                        diag.append("  ✓ 握手 cmd3（reply=").append(rep ? 1 : 0).append("）写入 ")
                                .append(w).append("ms，收到 ACK 2（设备版本 ").append(ver).append("）\n");
                        break;
                    }
                } catch (Exception ignored) { }
            }
            if (!ok3) {
                diag.append("  · 握手 cmd3（reply=").append(rep ? 1 : 0).append("）：800ms 内无 ACK\n");
            }
        }

        if (ok3) {
            skipCommand3 = true;   // 握手已完成，写入流程不要再发 cmd3
            noAck = false;
            sessionReady = true;
            sessionNote = "握手 OK（ACK 2）";
            diag.append("  → 会话已建立：使用标准 ACK 时序（写入时不再重复握手）\n");
            boolean ok5 = tryCommand(5, "会话自检 · 开批次 cmd5", 1200);
            if (ok5) {
                tryCommand(4, "会话自检 · 关批次 cmd4", 1200);
                optionalAck = false;
                diag.append("  ✓ 写通道自检通过：cmd5 有 ACK（全程严格应答）\n");
            } else {
                optionalAck = true;
                sessionNote = "握手 OK + 批次命令不回 ACK（应答可选）";
                diag.append("  ✓ 写通道可用：握手有 ACK，cmd5 这类批次命令本机不回 ACK——\n"
                        + "    这不是故障。写入改为「发完只等 300ms，等不到就继续」，\n"
                        + "    最后以读回逐字节比对为准。\n");
            }
            return;
        }

        diag.append("  cmd3 没拿到 ACK → 改用 cmd0x16 破冰 + cmd5 开批次\n");
        boolean ok16 = tryCommand(0x16, "重置日志状态 cmd0x16", 0);
        nap(150);
        boolean ok5 = tryCommand(5, "开批次 cmd5", 1200);
        if (ok5) {
            tryCommand(4, "关批次 cmd4", 1200);
            skipCommand3 = true;
            sessionReady = true;
            sessionNote = "跳过握手（0x16 + cmd5 可用）";
            diag.append("  → 会话已建立：写入流程将自动跳过 cmd3\n");
            return;
        }
        if (ok16) {
            skipCommand3 = true;
            noAck = true;
            sessionReady = true;
            sessionNote = "推流模式（设备不回 ACK，按固定间隔下发）";
            diag.append("  → 设备收命令但不回 ACK：切换为纯推流模式，后续按间隔连续下发，\n"
                    + "    写入完成后用「读回校验」核对，读通道是通的\n");
            return;
        }
        throw new IOException(sessionNote = "会话建立失败：握手、0x16、cmd5 全部没通过（详情见诊断）");
    }

    private void verifyIdentity() {
        identityMismatch = false;
        // 只发 16 字节短读（cmd 0x0A）：本机 6.0 固件对 cmd 11 批量读会直接 STALL 掉 OUT 端点，
        // 一旦 STALL，后面所有写入都是 0ms -1，整条链路就废了。
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 2; i++) {
            long addr = NAME_ADDRESS + i * 16L;
            byte[] chunk = shortReadBytes(addr, 16, "名称区 0x08001400+" + (i * 16) + "×16");
            if (chunk == null || chunk.length == 0) break;
            StringBuilder cur = new StringBuilder();
            for (byte b : chunk) {
                if (b == 0) {
                    if (cur.length() > 0) {
                        if (sb.length() > 0) sb.append(" / ");
                        sb.append(cur);
                        cur.setLength(0);
                    }
                } else if (cur.length() < 16) {
                    cur.append((char) (b & 0xFF));
                }
            }
            if (cur.length() > 0 && sb.length() == 0) sb.append(cur);
            if (chunk.length < 16) break;
        }
        deviceNames = sb.toString();
        diag.append("  名称区：").append(deviceNames.length() == 0 ? "(空)" : deviceNames).append('\n');
        if (deviceNames.length() > 0 && deviceNames.toUpperCase().indexOf("K2") < 0) {
            identityMismatch = true;
            diag.append("  警告：名称区未见 K2，写入前请自行确认设备型号\n");
        }
    }

    /** 短读一包并返回负载（去掉 10 字节头与 2 字节校验）；失败返回 null。 */
    private byte[] shortReadBytes(long addr, int len, String label) {
        clearOut();
        byte[] f = K2Protocol.buildFrame(10, new byte[]{
                (byte) addr, (byte) (addr >> 8), (byte) (addr >> 16), (byte) (addr >> 24), (byte) len
        }, false, 0L);
        try {
            write(f);
        } catch (IOException e) {
            diag.append("  ✗ ").append(label).append("：").append(e.getMessage()).append('\n');
            return null;
        }
        if (epIn == null) return null;
        byte[] in = new byte[64];
        int r = conn.bulkTransfer(epIn, in, in.length, 800);
        if (r <= 0) {
            diag.append("  · ").append(label).append(" 回包 n=").append(r).append('\n');
            return null;
        }
        int n = Math.max(0, Math.min(r - 10, K2Protocol.FRAME_SIZE - 10));
        byte[] out = new byte[n];
        System.arraycopy(in, 10, out, 0, n);
        return out;
    }


    /**
     * 读 27 字节 HID 报告描述符。它决定这条 HID 有没有报告 ID、
     * 输出报告的报文长度是多少——也就是「64 还是 65」的唯一权威答案。
     */
    private void readReportDescriptor() {
        int iface = usbInterface == null ? 0 : usbInterface.getId();
        byte[] buf = new byte[64];
        int n = conn.controlTransfer(0x81, 0x06, 0x2200, iface, buf, 27, CTRL_TIMEOUT);
        if (n <= 0) {
            clearEp0();
            n = conn.controlTransfer(0x81, 0x06, 0x2200, iface, buf, 27, CTRL_TIMEOUT);
        }
        if (n <= 0) {
            diag.append("  报告描述符读取失败 n=").append(n)
                    .append("（引导程序可能不实现该请求；不影响写入判定）\n");
            return;
        }
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < n; i++) hex.append(hex2(buf[i])).append(' ');
        diag.append("  报告描述符 ").append(n).append("B：").append(hex.toString().trim()).append('\n');

        int reportId = -1, repCount = -1, repSize = -1;
        java.util.List<int[]> outputs = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            int item = buf[i] & 0xFF;
            if (item == 0x85 && i + 1 < n) {            // Report ID
                reportId = buf[i + 1] & 0xFF;
            } else if (item == 0x95 && i + 1 < n) {      // Report Count
                repCount = buf[i + 1] & 0xFF;
            } else if (item == 0x75 && i + 1 < n) {      // Report Size
                repSize = buf[i + 1] & 0xFF;
            } else if (item == 0x91) {                   // Output (Data)
                outputs.add(new int[]{reportId, repCount, repSize});
            }
        }
        diag.append("  解析：报告 ID=").append(reportId < 0 ? "无（0）" : String.valueOf(reportId));
        if (outputs.isEmpty()) {
            diag.append("  未找到 Output 条目\n");
        } else {
            for (int[] o : outputs) {
                int bytes = o[1] > 0 && o[2] > 0 ? (o[1] * o[2]) / 8 : -1;
                diag.append("  Output 报告：count=").append(o[1]).append(" size=").append(o[2])
                        .append("bit → ").append(bytes > 0 ? bytes + " 字节" : "未知")
                        .append(o[0] >= 0 ? "（含报告 ID 字节，线上 " + (bytes + 1) + "B）" : "（无报告 ID，线上 " + bytes + "B）");
            }
            diag.append('\n');
        }
    }

    /** 直接解析内核交给 usbfs 的原始描述符：不经过设备、不会被 STALL，最可信。 */
    private void dumpRawDescriptors() {
        byte[] raw;
        try {
            raw = conn.getRawDescriptors();
        } catch (Exception e) {
            diag.append("getRawDescriptors 异常：").append(e).append('\n');
            return;
        }
        if (raw == null || raw.length < 18) {
            diag.append("getRawDescriptors 返回空\n");
            return;
        }
        int numConfigs = raw[17] & 0xFF;
        diag.append("原始描述符 ").append(raw.length).append("B  bDeviceClass=").append(raw[4] & 0xFF)
                .append("  配置数=").append(numConfigs).append('\n');
        int i = 0, shown = 0;
        StringBuilder hex = new StringBuilder();
        while (i + 1 < raw.length && shown < 512) {
            int len = raw[i] & 0xFF;
            int type = raw[i + 1] & 0xFF;
            if (len < 2) break;
            if (type == 2 && i + 8 < raw.length) {
                int total = (raw[i + 2] & 0xFF) | ((raw[i + 3] & 0xFF) << 8);
                diag.append("  配置 长度=").append(total)
                        .append(" 接口数=").append(raw[i + 4] & 0xFF)
                        .append(" 配置值=").append(raw[i + 5] & 0xFF)
                        .append(" 属性=0x").append(hex2(raw[i + 7]))
                        .append(" 最大电流=").append((raw[i + 8] & 0xFF) * 2).append("mA\n");
            } else if (type == 4 && i + 8 < raw.length) {
                diag.append("    接口 ").append(raw[i + 2] & 0xFF)
                        .append(" 类=").append(raw[i + 5] & 0xFF)
                        .append(" 子类=").append(raw[i + 6] & 0xFF)
                        .append(" 协议=").append(raw[i + 7] & 0xFF)
                        .append(" 端点数=").append(raw[i + 4] & 0xFF).append('\n');
            } else if (type == 5 && i + 6 < raw.length) {
                diag.append("      端点 0x").append(hex2(raw[i + 2]))
                        .append(" 类型=").append((raw[i + 3] & 0xFF) & 0x03)
                        .append(" 包=").append((raw[i + 4] & 0xFF) | ((raw[i + 5] & 0xFF) << 8))
                        .append(" bInterval=").append(raw[i + 6] & 0xFF).append('\n');
            } else if (type == 0x21 && i + 8 < raw.length) {
                int rdLen = (raw[i + 7] & 0xFF) | ((raw[i + 8] & 0xFF) << 8);
                diag.append("      HID 描述符 版本=").append(raw[i + 2] & 0xFF).append('.')
                        .append(raw[i + 3] & 0xFF).append(" 报告描述符长度=").append(rdLen)
                        .append(rdLen == 0 ? "（0 = 没有真实 HID 报告描述符）" : "").append('\n');
            }
            for (int k = 0; k < len && i + k < raw.length && hex.length() < 400; k++) {
                hex.append(hex2(raw[i + k])).append(' ');
            }
            i += len;
            shown += len;
        }
        diag.append("  原始字节：").append(hex.toString().trim()).append('\n');
    }

    /** 显式 SET_CONFIGURATION：没配置过就没有端点，端点传输会立刻 -1。 */
    private void ensureConfigured(UsbDevice d) {
        int n = d.getConfigurationCount();
        if (n <= 0) {
            diag.append("  设备没有可用配置（配置数=0），端点无法启用\n");
            return;
        }
        for (int i = 0; i < n; i++) {
            UsbConfiguration cfg = d.getConfiguration(i);
            if (cfg == null) continue;
            boolean ok = false;
            try {
                ok = conn.setConfiguration(cfg);
            } catch (Exception e) {
                diag.append("  setConfiguration 异常：").append(e.getMessage()).append('\n');
            }
            diag.append("  setConfiguration(id=").append(cfg.getId()).append(")=").append(ok).append('\n');
            if (ok) return;
        }
    }

    /**
     * 标准请求读设备/配置描述符：一次把 bNumConfigurations、接口类、端点 bInterval、
     * 以及配置里内嵌的 HID 描述符（0x21）全打出来。
     * 这些是标准请求，不会挂起 HID 类端点，所以可以安全地在写之前做。
     */
    private void dumpDescriptors() {
        byte[] dd = new byte[18];
        int n = conn.controlTransfer(0x80, 0x06, 0x0100, 0x0000, dd, dd.length, CTRL_TIMEOUT);
        if (n >= 18) {
            diag.append("设备描述符：USB ").append(dd[2] & 0xFF).append('.').append((dd[3] & 0xFF) >> 4)
                    .append("  bDeviceClass=").append(dd[4] & 0xFF)
                    .append("  配置数=").append(dd[17] & 0xFF)
                    .append("  VID:PID=").append(hex2(dd[8])).append(hex2(dd[9])).append(':')
                    .append(hex2(dd[10])).append(hex2(dd[11])).append('\n');
        } else {
            diag.append("设备描述符读取失败 n=").append(n).append('\n');
        }

        byte[] cd = new byte[256];
        int m = conn.controlTransfer(0x80, 0x06, 0x0200, 0x0000, cd, cd.length, CTRL_TIMEOUT);
        if (m < 9) {
            diag.append("配置描述符读取失败 n=").append(m).append('\n');
            return;
        }
        int total = (cd[2] & 0xFF) | ((cd[3] & 0xFF) << 8);
        diag.append("配置描述符：长度=").append(total)
                .append(" 接口数=").append(cd[4] & 0xFF)
                .append(" 配置值=").append(cd[5] & 0xFF)
                .append(" 属性=0x").append(hex2(cd[7]))
                .append(" 最大电流=").append((cd[8] & 0xFF) * 2).append("mA\n");

        int i = 0;
        while (i + 1 < m && i < total) {
            int len = cd[i] & 0xFF;
            int type = cd[i + 1] & 0xFF;
            if (len < 2) break;
            if (type == 4 && len >= 9 && i + 8 < m) {
                diag.append("  接口 ").append(cd[i + 2] & 0xFF)
                        .append(" 类=").append(cd[i + 5] & 0xFF)
                        .append(" 子类=").append(cd[i + 6] & 0xFF)
                        .append(" 协议=").append(cd[i + 7] & 0xFF)
                        .append(" 端点数=").append(cd[i + 4] & 0xFF).append('\n');
            } else if (type == 5 && len >= 7 && i + 6 < m) {
                int attr = cd[i + 3] & 0xFF;
                int size = (cd[i + 4] & 0xFF) | ((cd[i + 5] & 0xFF) << 8);
                diag.append("    端点 0x").append(hex2(cd[i + 2]))
                        .append(" 类型=").append(attr & 0x03)
                        .append(" 包=").append(size)
                        .append(" bInterval=").append(cd[i + 6] & 0xFF).append('\n');
            } else if (type == 0x21 && len >= 9 && i + 8 < m) {
                int rdLen = (cd[i + 7] & 0xFF) | ((cd[i + 8] & 0xFF) << 8);
                diag.append("    HID 描述符 版本=").append(cd[i + 2] & 0xFF).append('.').append(cd[i + 3] & 0xFF)
                        .append(" 报告描述符长度=").append(rdLen)
                        .append(rdLen == 0 ? "（0 = 该接口没有真实 HID 描述符）" : "").append('\n');
            }
            i += len;
        }
    }

    private static String hex2(int b) {
        String h = Integer.toHexString(b & 0xFF).toUpperCase();
        return h.length() == 1 ? "0" + h : h;
    }

    private int ep0SelfTest() {
        byte[] buf = new byte[18];
        return conn.controlTransfer(0x80, 0x06, 0x0100, 0x0000, buf, buf.length, CTRL_TIMEOUT);
    }

    private int endpointHalt(int epAddress) {
        try {
            byte[] st = new byte[2];
            int n = conn.controlTransfer(0x82, 0x00, 0x0000, epAddress & 0xFF, st, 2, CTRL_TIMEOUT);
            if (n < 2) return -1;
            return st[0] & 0x01;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 无条件给端点发 CLEAR_FEATURE(HALT)。
     * 本设备不支持 GET_STATUS（恒返回 -1），所以「先查再清」永远清不掉；
     * 而中断端点一旦 STALL，后续写入会在本机瞬间返回 EPIPE（用时 0ms），必须显式复位。
     * 对健康端点发这个请求是标准 no-op，不会造成副作用。
     */
    private void clearHalt(int epAddress) {
        try {
            conn.controlTransfer(0x02, 0x01, 0x0000, epAddress & 0xFF, new byte[0], 0, CTRL_TIMEOUT);
        } catch (Exception ignored) { }
    }

    private void clearOut() {
        clearHalt(epOut == null ? 0x01 : epOut.getAddress());
        clearHalt(0x00); // 顺带复位 EP0
    }

    /** 给协议层用：读/写前无条件清一次 OUT 端点 halt。 */
    @Override
    public void resetOut() { clearOut(); }

    /* ---------------- 传输 ---------------- */

    @Override
    public void write(byte[] frame64) throws IOException {
        if (conn == null) throw new IOException("设备未连接");
        if (frame64.length != K2Protocol.FRAME_SIZE) throw new IOException("只能发送 64 字节帧");

        byte[] buf = prefixMode == 1 ? withReportId(frame64) : frame64;
        long t0 = System.currentTimeMillis();
        int n;
        switch (channel) {
            case SET_REPORT_OUT:
                n = controlSet(0x0200, buf);
                break;
            case SET_REPORT_FEATURE:
                n = controlSet(0x0300, buf);
                break;
            case VENDOR_OUT:
                n = controlVendor(buf);
                break;
            case EP_REQUEST:
                n = requestOut(buf);
                break;
            default: // AUTO / EP_BULK
                if (epOut == null) throw new IOException("该接口没有 OUT 端点");
                n = conn.bulkTransfer(epOut, buf, buf.length, WRITE_TIMEOUT);
                break;
        }
        long ms = System.currentTimeMillis() - t0;
        boolean endpointPath = channel == AUTO || channel == EP_BULK || channel == EP_REQUEST;
        if (n == buf.length) return;

        // 端点 halt 清一次再重发一次：本机固件偶尔会瞬时拒绝，重发常常就过去了。
        if (n < 0 && endpointPath) {
            clearHalt(epOut.getAddress());
            clearHalt(0x00);
            nap(30);
            n = conn.bulkTransfer(epOut, buf, buf.length, WRITE_TIMEOUT);
            if (n == buf.length) {
                diag.append("  · 写入曾被拒（-1），清 halt 后重发成功\n");
                return;
            }
        }
        if (n < 0) {
            String halt = "";
            if (endpointPath && epOut != null) {
                halt = "，端点 halt=" + endpointHalt(epOut.getAddress());
                clearHalt(epOut.getAddress());
            }
            clearOut();
            throw new IOException("写入被拒绝：" + n + "，用时" + ms + "ms" + halt
                    + (ms < 30 ? "（瞬时拒绝：未进 DFU，或端点已被前一个非法包挂起）"
                               : "（等到超时：设备不收数据）"));
        }
        throw new IOException("只发出 " + n + "/" + buf.length + " 字节，用时" + ms + "ms");
    }

    private static byte[] withReportId(byte[] frame64) {
        byte[] buf = new byte[65];
        buf[0] = 0;
        System.arraycopy(frame64, 0, buf, 1, frame64.length);
        return buf;
    }

    /** 官方 HidD_SetOutputReport / SetFeature 的等价写法：bmRequestType 0x21、wIndex = 接口号。 */
    private int controlSet(int wValue, byte[] buf) {
        if (usbInterface == null) return -1;
        return conn.controlTransfer(0x21, 0x09, wValue, usbInterface.getId(), buf, buf.length, WRITE_TIMEOUT);
    }

    private int controlVendor(byte[] buf) {
        if (usbInterface == null) return -1;
        return conn.controlTransfer(0x40, 0x01, 0x0000, usbInterface.getId(), buf, buf.length, WRITE_TIMEOUT);
    }

    private void clearEp0() {
        try { conn.controlTransfer(0x02, 0x01, 0x0000, 0x0000, null, 0, CTRL_TIMEOUT); } catch (Exception ignored) { }
    }

    public String variantName() {
        String ch;
        switch (channel) {
            case SET_REPORT_OUT: ch = "SET_REPORT 输出报告"; break;
            case SET_REPORT_FEATURE: ch = "SET_REPORT 特性报告"; break;
            case VENDOR_OUT: ch = "厂商控制请求"; break;
            case EP_REQUEST: ch = "OUT 端点 UsbRequest"; break;
            case EP_BULK: ch = "OUT 端点 bulkTransfer"; break;
            default: ch = "OUT 端点 bulkTransfer"; break;
        }
        return ch + (prefixMode == 1 ? " · 65B(ID0+帧)" : " · 64B 裸帧");
    }

    @Override
    public byte[] read(int timeoutMs) throws IOException {
        if (conn == null) throw new IOException("设备未连接");
        if (epIn == null) return null;

        // Android 的 bulkTransfer timeout=0 是「无限等待」而不是「立即返回」——
        // drain() 调 read(0) 时会永远卡死（之前进度条 0% 一动不动、计时一直涨的原因）。
        // 这里把等待下限钳到 1ms，并只用 64 字节缓冲直接 bulkTransfer（实测 4ms 回包），
        // 不再用会 requestWait() 永久阻塞的 UsbRequest 兜底。
        int wait = Math.max(1, Math.min(timeoutMs, READ_TIMEOUT));
        byte[] buf = new byte[64];
        int n = conn.bulkTransfer(epIn, buf, buf.length, wait);
        if (n <= 0) return null;
        byte[] out = new byte[n];
        System.arraycopy(buf, 0, out, 0, n);
        return out;
    }

    private int requestOut(byte[] buf) {
        if (epOut == null) return -1;
        UsbRequest req = new UsbRequest();
        try {
            if (!req.initialize(conn, epOut)) return -2;
            ByteBuffer bb = ByteBuffer.allocateDirect(buf.length);
            bb.put(buf);
            bb.position(0);
            if (!req.queue(bb, buf.length)) return -3;
            UsbRequest done = waitRequest(req, WRITE_TIMEOUT);
            if (done != req) return -4;
            return buf.length;
        } catch (Exception e) {
            return -5;
        } finally {
            try { req.close(); } catch (Exception ignored) { }
        }
    }

    private int requestIn(byte[] buf, int timeoutMs) {
        UsbRequest req = new UsbRequest();
        try {
            if (!req.initialize(conn, epIn)) return -1;
            ByteBuffer bb = ByteBuffer.allocateDirect(buf.length);
            if (!req.queue(bb, buf.length)) return -1;
            UsbRequest done = waitRequest(req, timeoutMs);
            if (done != req) return -1;
            int n = buf.length;
            bb.position(0);
            bb.get(buf, 0, Math.min(n, buf.length));
            return n;
        } catch (Exception e) {
            return -1;
        } finally {
            try { req.close(); } catch (Exception ignored) { }
        }
    }

    private UsbRequest waitRequest(final UsbRequest req, int timeoutMs) {
        Thread wd = new Thread(new Runnable() {
            @Override
            public void run() {
                try { Thread.sleep(timeoutMs); } catch (InterruptedException e) { return; }
                try { req.cancel(); } catch (Exception ignored) { }
            }
        });
        wd.setDaemon(true);
        wd.start();
        UsbRequest done = conn.requestWait();
        wd.interrupt();
        return done;
    }

    public UsbDeviceConnection connection() { return conn; }

    public static String modeName(int m) {
        return "OUT端点 64B";
    }

    @Override
    public void close() {
        if (conn != null) {
            try {
                if (usbInterface != null) conn.releaseInterface(usbInterface);
            } catch (Exception ignored) { }
            try { conn.close(); } catch (Exception ignored) { }
            conn = null;
            usbInterface = null;
        }
    }
}
