package com.marvis.k2dial;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * K2 64 字节 HID 帧协议。
 * 结构来自官方主机程序的静态分析：帧头 FF 55，命令在偏移 8，负载长度在偏移 9，
 * 负载空间 52 字节，两层校验分别为 sum(frame[8:62]) 与 sum(frame[:62])。
 */
public class K2Protocol {

    public static final int FRAME_SIZE = 64;
    public static final int PAYLOAD_SIZE = 52;
    public static final int WRITE_CHUNK = 40;

    public interface Transport {
        void write(byte[] frame64) throws IOException;
        /** 返回 64 或 65 字节原始报告；无数据返回 null。 */
        byte[] read(int timeoutMs) throws IOException;
    }

    /** 可选能力：读/写前复位 OUT 端点（清 halt）。 */
    public interface EndpointReset { void resetOut(); }

    public static class K2Exception extends IOException {
        public K2Exception(String message) { super(message); }
    }

    public static class Packet {
        public final int command;
        public final byte[] payload;
        public final byte[] raw;
        Packet(int command, byte[] payload, byte[] raw) {
            this.command = command; this.payload = payload; this.raw = raw;
        }
    }

    private final Transport transport;
    private final int timeoutMs;
    private long tickBase = System.nanoTime();

    public K2Protocol(Transport transport, int timeoutMs) {
        this.transport = transport;
        this.timeoutMs = timeoutMs;
    }

    // ---------- 帧 ----------

    public static byte[] buildFrame(int command, byte[] payload, boolean reply) {
        return buildFrame(command, payload, reply, (System.nanoTime() / 1000000L) & 0xFFFFFFFFL);
    }

    /** 可注入 tick，用于与参考实现逐字节对拍。 */
    public static byte[] buildFrame(int command, byte[] payload, boolean reply, long tick) {
        if (command < 0 || command > 255) throw new IllegalArgumentException("命令无效");
        int len = payload == null ? 0 : payload.length;
        if (len > PAYLOAD_SIZE) throw new IllegalArgumentException("负载超过 52 字节");
        tick = tick & 0xFFFFFFFFL;

        byte[] f = new byte[FRAME_SIZE];
        f[0] = (byte) 0xFF;
        f[1] = (byte) 0x55;
        f[2] = (byte) (tick / 1000);
        f[3] = (byte) (tick % 1000);
        int flag = (int) ((tick / 30) & 0x7F);
        f[4] = (byte) (reply ? (flag | 0x80) : flag);
        f[5] = (byte) (tick / 100);
        f[6] = (byte) (tick % 100);
        f[7] = (byte) (tick / 80);
        f[8] = (byte) command;
        f[9] = (byte) len;
        if (len > 0) System.arraycopy(payload, 0, f, 10, len);
        int inner = 0;
        for (int i = 8; i < 62; i++) inner += f[i] & 0xFF;
        f[62] = (byte) inner;
        int outer = 0;
        for (int i = 0; i < 62; i++) outer += f[i] & 0xFF;
        f[63] = (byte) outer;
        return f;
    }

    public static Packet parseFrame(byte[] raw) throws K2Exception {
        if (raw.length != FRAME_SIZE) throw new K2Exception("HID 帧长度错误：" + raw.length);
        if ((raw[0] & 0xFF) != 0xFF || (raw[1] & 0xFF) != 0x55) throw new K2Exception("回包魔数错误");
        int len = raw[9] & 0xFF;
        if (len > PAYLOAD_SIZE) throw new K2Exception("回包负载超过 52 字节");
        int inner = 0;
        for (int i = 8; i < 62; i++) inner += raw[i] & 0xFF;
        if ((raw[62] & 0xFF) != (inner & 0xFF)) throw new K2Exception("回包内层校验失败");
        int outer = 0;
        for (int i = 0; i < 62; i++) outer += raw[i] & 0xFF;
        if ((raw[63] & 0xFF) != (outer & 0xFF)) throw new K2Exception("回包外层校验失败");
        byte[] payload = new byte[len];
        System.arraycopy(raw, 10, payload, 0, len);
        return new Packet(raw[8] & 0xFF, payload, raw);
    }

    private static byte[] normalize(byte[] raw) {
        if (raw == null) return null;
        if (raw.length == FRAME_SIZE) return raw;
        if (raw.length == FRAME_SIZE + 1 && raw[0] == 0) {
            byte[] out = new byte[FRAME_SIZE];
            System.arraycopy(raw, 1, out, 0, FRAME_SIZE);
            return out;
        }
        return null;
    }

    // ---------- 事务 ----------

    public void drain() throws IOException {
        int invalid = 0;
        for (int i = 0; i < 256; i++) {
            byte[] raw = normalize(transport.read(0));
            if (raw == null) return;
            Packet p;
            try {
                p = parseFrame(raw);
            } catch (K2Exception e) {
                // 应用模式下设备会周期性上报 HID 数据，不是协议帧，直接丢弃。
                if (++invalid > 16) throw e;
                continue;
            }
            if (p.command == 1) throw new K2Exception("设备在请求前报告错误");
            if (p.command == 2 && optionalAck) continue;   // 应答可选模式下迟到的 ACK，直接丢
            if (p.command != 21) {
                throw new K2Exception(String.format("发现未消费回包 0x%02X，停止以免误配 ACK", p.command));
            }
        }
        throw new K2Exception("接收队列持续产生数据");
    }

    private void send(int command, byte[] payload, boolean reply) throws IOException {
        transport.write(buildFrame(command, payload, reply));
    }

    private byte[] receive(int expected, long deadlineMs) throws IOException {
        int invalid = 0;
        while (true) {
            int remain = (int) (deadlineMs - nowMs());
            if (remain <= 0) throw new K2Exception(String.format("等待命令 0x%02X 超时", expected));
            byte[] raw = normalize(transport.read(Math.max(1, remain)));
            if (raw == null) continue;
            Packet p;
            try {
                p = parseFrame(raw);
            } catch (K2Exception e) {
                if (++invalid > 16) throw e;
                continue;
            }
            if (p.command == 1) throw new K2Exception("设备拒绝请求：" + hex(p.payload));
            if (p.command == 21) continue;
            if (p.command == 2 && optionalAck) continue;   // 应答可选模式下迟到的 ACK，直接丢
            if (p.command != expected) {
                throw new K2Exception(String.format("回包 0x%02X 与预期 0x%02X 不一致", p.command, expected));
            }
            return p.payload;
        }
    }

    private long nowMs() { return (System.nanoTime() - tickBase) / 1000000L; }

    /** 6.0 引导程序不接受 cmd3 握手时，由传输层置位，这里直接跳过。 */
    public boolean skipCommand3 = false;

    /** 推流模式：设备收到命令但不回 ACK 时置位，只发不等，靠固定间隔节流。 */
    public boolean noAck = false;

    /**
     * 应答可选：握手会回 ACK 2，但 cmd5 开批次不一定回。
     * 置位后写类命令只等一个很短的窗口，等不到就继续（不抛异常），
     * 最终以读回校验为准；读类命令仍然严格等应答。
     */
    public boolean optionalAck = false;
    private int paceMs = 12;

    public void command(int code) throws IOException {
        if (code == 3 && skipCommand3) return;
        if (noAck) {
            sendOnly(code);
            pace();
            return;
        }
        if (optionalAck) {
            drain();
            send(code, null, false);
            try { receive(2, nowMs() + 200); } catch (IOException ignored) { }
            pace();
            return;
        }
        drain();
        send(code, null, true);
        receive(2, nowMs() + timeoutMs);
    }

    private void pace() {
        if (paceMs <= 0) return;
        try { Thread.sleep(paceMs); } catch (InterruptedException ignored) { }
    }

    /** 只发一帧，不等回包（用于单独确认写通道是否可用）。 */
    public void sendOnly(int code) throws IOException {
        drain();
        send(code, null, true);
    }

    /** 在指定超时内等待某命令的回包。 */
    public byte[] awaitCommand(int expected, int timeoutMs) throws IOException {
        return receive(expected, nowMs() + Math.max(1, timeoutMs));
    }

    public void command(int code, byte[] payload) throws IOException {
        drain();
        if (optionalAck) {
            send(code, payload, false);
            try { receive(2, nowMs() + 200); } catch (IOException ignored) { }
            pace();
            return;
        }
        send(code, payload, true);
        receive(2, nowMs() + timeoutMs);
    }

    public void eraseSector(long address) throws IOException {
        drain();
        send(8, le32(address), false);
        if (noAck) pace();
        else if (optionalAck) sleepMs(45);   // 社区工具：擦一扇区等 0.043s
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    public void writeMemory(long address, byte[] data, int offset, int length) throws IOException {
        for (int pos = 0; pos < length; pos += WRITE_CHUNK) {
            int n = Math.min(WRITE_CHUNK, length - pos);
            drain();
            byte[] payload = new byte[5 + n];
            putLe32(payload, 0, address + offset + pos);
            payload[4] = (byte) n;
            System.arraycopy(data, offset + pos, payload, 5, n);
            send(9, payload, false);
            if (optionalAck) pace();
        }
    }

    /**
     * 读 flash。6.0 固件对 cmd 11（批量读）会直接 STALL 掉 OUT 端点，
     * 临时一次就把整条链路弄死，所以这里全程改用 cmd 0x0A 短读分片（16 字节一包，
     * 已在实机上验证可用）。帧格式与成功的短读一致：tick=0、reply=false。
     */
    public byte[] readMemory(long address, int size) throws IOException {
        if (size < 1 || size > 1024) throw new IllegalArgumentException("读回长度必须在 1-1024");
        if (transport instanceof EndpointReset) ((EndpointReset) transport).resetOut();
        drain();
        ByteArrayOutputStream out = new ByteArrayOutputStream(size);
        long deadline = nowMs() + timeoutMs + (size / SHORT_CHUNK + 1) * 200L;
        while (out.size() < size) {
            int n = Math.min(SHORT_CHUNK, size - out.size());
            byte[] payload = new byte[5];
            putLe32(payload, 0, address + out.size());
            payload[4] = (byte) n;
            transport.write(buildFrame(10, payload, false, 0L));
            byte[] chunk = receive(10, deadline);
            if (chunk.length != n) {
                throw new K2Exception("短读长度错误：" + chunk.length + "，预期 " + n);
            }
            out.write(chunk, 0, chunk.length);
        }
        return out.toByteArray();
    }

    public static final int SHORT_CHUNK = 16;

    // ---------- 小工具 ----------

    static byte[] le32(long v) {
        return new byte[]{(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
    }

    static void putLe32(byte[] b, int off, long v) {
        b[off] = (byte) v; b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16); b[off + 3] = (byte) (v >> 24);
    }

    public static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < data.length && i < 16; i++) sb.append(String.format("%02X", data[i]));
        return sb.toString();
    }

    static ByteBuffer le(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }
}
