package com.marvis.k2dial;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** K2 表盘资源：固定 flash 地址、扇区分配、格式校验与写入事务。 */
public class K2Resource {

    public static final int SECTOR = 2048;
    public static final byte[] MAGIC = {(byte) 0x5A, (byte) 0xA5, (byte) 0x5A, (byte) 0xA5};
    public static final int[] FONT_HEIGHTS = {11, 16, 21, 27, 40, 46, 58};
    /** index -> {精度字节位置, 最小值, 最大值} */
    public static final int[][] PRECISION = {
            {0, 2, 7}, {1, 2, 7}, {2, 3, 7}, null, {3, 2, 3}, {4, 2, 3},
            null, null, null, {5, 2, 3}, {6, 2, 3}, null, null, null, null, {7, 3, 7}
    };

    public interface Progress {
        void onProgress(String stage, int done, int total);
    }

    /** 最近一次 backup() 落盘的文件，供界面显示。 */
    public File lastBackupFile;
    public final String kind;
    public final long address;
    public final int size;
    public final int sectors;

    public static final K2Resource LAYOUT = new K2Resource("layout", 0x080E4000L, 400, 1);
    public static final K2Resource BACKGROUND = new K2Resource("background", 0x080C6800L, 115208, 57);
    public static final K2Resource STARTUP = new K2Resource("startup", 0x080E4800L, 110458, 54);

    private K2Resource(String kind, long address, int size, int sectors) {
        this.kind = kind; this.address = address; this.size = size; this.sectors = sectors;
    }

    public int allocation() { return sectors * SECTOR; }

    public String label() {
        switch (kind) {
            case "layout": return "表盘参数";
            case "background": return "表盘背景";
            case "startup": return "开机图";
            default: return kind;
        }
    }

    // ---------- 校验 ----------

    public void validate(byte[] data) throws IOException {
        if (data == null) throw new IOException(label() + "未选择");
        if (data.length != size) {
            throw new IOException(label() + "长度应为 " + size + "，实际 " + data.length);
        }
        if (!startsWithMagic(data) || !endsWithMagic(data)) {
            throw new IOException(label() + "首尾标记不是 0xA55AA55A");
        }
        if (!"layout".equals(kind)) return;

        for (int i = 0; i < 17; i++) {
            int o = 4 + i * 10;
            int enabled = data[o + 8] & 0xFF;
            int font = data[o + 9] & 0xFF;
            if (enabled != 0 && enabled != 1) throw new IOException("元素 " + (i + 1) + " 开关无效");
            if (i != 13 && i != 14 && enabled == 1 && font >= FONT_HEIGHTS.length) {
                throw new IOException("元素 " + (i + 1) + " 字体无效");
            }
            if (enabled == 1 && i < PRECISION.length && PRECISION[i] != null) {
                int[] pf = PRECISION[i];
                int v = data[224 + pf[0]] & 0xFF;
                if (v < pf[1] || v > pf[2]) {
                    throw new IOException("元素 " + (i + 1) + " 小数位应在 " + pf[1] + ".." + pf[2]);
                }
            }
        }
        for (int i = 224; i < 232; i++) {
            if ((data[i] & 0xFF) > 9) throw new IOException("精度字节超出范围");
        }
    }

    static boolean startsWithMagic(byte[] d) {
        return d.length >= 4 && d[0] == MAGIC[0] && d[1] == MAGIC[1] && d[2] == MAGIC[2] && d[3] == MAGIC[3];
    }

    static boolean endsWithMagic(byte[] d) {
        int n = d.length;
        return n >= 4 && d[n - 4] == MAGIC[0] && d[n - 3] == MAGIC[1]
                && d[n - 2] == MAGIC[2] && d[n - 1] == MAGIC[3];
    }

    // ---------- 设备操作 ----------

    public byte[] readAll(K2Protocol p, Progress cb, String stage) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(allocation());
        cb.onProgress(stage, 0, allocation());
        for (int off = 0; off < allocation(); off += 1024) {
            byte[] block = p.readMemory(address + off, Math.min(1024, allocation() - off));
            out.write(block, 0, block.length);
            cb.onProgress(stage, out.size(), allocation());
        }
        return out.toByteArray();
    }

    /** 写前把整片扇区读两遍并落盘，两遍不一致则中止。 */
    public byte[] backup(K2Protocol p, File dir, Progress cb) throws IOException {
        byte[] first = readAll(p, cb, "备份读取");
        byte[] second = readAll(p, cb, "备份复核");
        if (!java.util.Arrays.equals(first, second)) {
            throw new IOException("两遍读取不一致，已停止，未擦写任何扇区");
        }
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建备份目录");
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File f = new File(dir, kind + "-" + ts + ".bin");
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(first);
            fos.getFD().sync();
        } finally {
            fos.close();
        }
        lastBackupFile = f;
        return first;
    }

    /**
     * 官方流程：22 清日志 → 5 开批次 → 8 逐扇区擦除 → 4 关批次
     * → 5 开批次 → 9 按 1024 分块写入（内部再按 40 分包）→ 4 关批次
     * → 读回逐字节比对 → 23 结束会话。
     */
    public void write(K2Protocol p, byte[] image, Progress cb) throws IOException {
        // 官方流程每次都从握手开始，不假设连接时的握手仍然有效。
        p.command(3);
        p.command(22);
        writeBody(p, image, cb);
        cb.onProgress("结束", 0, 1);
        p.command(23);
        cb.onProgress("结束", 1, 1);
    }

    /**
     * 批量模式：只做擦除 / 写入 / 读回，不含握手（cmd3、cmd22）与结束（cmd23）。
     * 用于「一次会话连续写多份资源」——因为 cmd23 会让设备重启并退出烧录模式，
     * 只能在整批最后调用一次，否则第二段起会失败。
     */
    public void writeBody(K2Protocol p, byte[] image, Progress cb) throws IOException {
        if (image.length != allocation()) {
            throw new IOException(label() + "写入必须覆盖完整扇区：" + allocation());
        }
        cb.onProgress("擦除", 0, sectors);
        p.command(5);
        for (int i = 0; i < sectors; i++) {
            p.eraseSector(address + (long) i * SECTOR);
            cb.onProgress("擦除", i + 1, sectors);
        }
        p.command(4);

        cb.onProgress("写入", 0, image.length);
        p.command(5);
        for (int off = 0; off < image.length; off += 1024) {
            int len = Math.min(1024, image.length - off);
            p.writeMemory(address, image, off, len);
            cb.onProgress("写入", off + len, image.length);
        }
        p.command(4);

        byte[] actual = readAll(p, cb, "读回校验");
        if (!java.util.Arrays.equals(actual, image)) {
            int idx = 0;
            while (idx < actual.length && idx < image.length && actual[idx] == image[idx]) idx++;
            throw new IOException(String.format("读回不一致：0x%08X，未结束会话", address + idx));
        }
    }

    /** payload 覆盖到整片扇区，尾部保留设备原数据。 */
    public static byte[] merge(byte[] payload, byte[] originalAllocation) {
        byte[] image = new byte[originalAllocation.length];
        System.arraycopy(originalAllocation, 0, image, 0, image.length);
        System.arraycopy(payload, 0, image, 0, Math.min(payload.length, image.length));
        return image;
    }

    public static String sha256(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
