#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
K2 (0716:5060) 首包/模式探针 · 修正版

为什么重写原 06-artifacts/pc-k2-probe.py：
  1. 原脚本 build_handshake() 把命令写到了偏移 2（那里是 tick/1000），
     偏移 8 的命令是 0，两个校验字节也没算 —— 发出去的必然是非法帧，
     设备只会 STALL，于是无论设备好坏都会得出"设备侧问题"的伪结论。
  2. 原脚本先试 64B 再试 65B，同一进程里连续两包；
     一旦前一包非法，端点会被挂起，第二包的失败就毫无诊断价值。
     本脚本默认「一包定生死」：只发第一包，看返回值和回包。

用法：
    pip install hid
    python3 k2-hid-probe.py --read-only     # 先只读 1.5s，判定普通模式 / DFU
    拔插一次（保持 DFU）后：
    python3 k2-hid-probe.py --send          # 只发一帧握手，观察返回值与回包

判读：
    写返回 64 且收到命令 2   → 设备与协议都正常，问题在手机端 USB 栈
    写返回 64 但无回包       → 设备只收不回，先怀疑 IN 端点/读路径
    写返回 -1 且用时 < 20ms  → 端点被 STALL：要么设备没进 DFU，要么前面的非法包把它挂起了
    写返回 -1 且用时接近超时 → 设备 NAK 不收数据（主机侧等待问题）
    只读里出现命令 0x1A      → 还在普通模式，写入必然失败，按住减号键重新进 DFU

注意：报告 ID 0 在线上不存在。hidapi 的 write(b"\\0"+frame) 里那个 0 会被
HID 层剥掉，设备实际收到的是 64 字节。所以任何"65 字节"的直接端点写都是非法帧。
"""
import argparse
import struct
import sys
import time

VID, PID = 0x0716, 0x5060
FRAME = 64
PAYLOAD = 52


def build_frame(command: int, payload: bytes = b"", reply: bool = True, tick: int = None) -> bytes:
    """与参考实现 k2up/protocol.py::build_frame 逐字节一致。"""
    if not 0 <= command <= 255 or len(payload) > PAYLOAD:
        raise ValueError("命令或负载长度无效")
    tick = (int(time.monotonic() * 1000) if tick is None else tick) & 0xFFFFFFFF
    header = (0xFF, 0x55, tick // 1000, tick % 1000,
              ((tick // 30) | 0x80) if reply else ((tick // 30) & 0x7F),
              tick // 100, tick % 100, tick // 80)
    f = bytearray(x & 0xFF for x in header)
    f.extend(bytes((command, len(payload))) + payload.ljust(PAYLOAD, b"\0"))
    f.append(sum(f[8:62]) & 0xFF)
    f.append(sum(f[:62]) & 0xFF)
    return bytes(f)


def parse_frame(raw: bytes):
    if not raw:
        return None
    raw = bytes(raw)
    if len(raw) == FRAME + 1 and raw[0] == 0:
        raw = raw[1:]
    if len(raw) != FRAME or raw[:2] != b"\xff\x55":
        return ("raw", raw)
    if raw[62] != sum(raw[8:62]) & 0xFF or raw[63] != sum(raw[:62]) & 0xFF:
        return ("badsum", raw)
    return (raw[8], raw[10:10 + raw[9]], raw)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--read-only", action="store_true", help="只读，判定模式，不发送任何数据")
    ap.add_argument("--send", action="store_true", help="发送一帧握手（命令 3），等待 ACK 2")
    ap.add_argument("--seconds", type=float, default=1.5, help="读窗口秒数，默认 1.5")
    ap.add_argument("--timeout", type=int, default=2000, help="单包写超时毫秒，默认 2000")
    ap.add_argument("--path-hex", default=None, help="多接口时用 devices 输出的 path 十六进制值定位")
    a = ap.parse_args()
    if not (a.read_only or a.send):
        ap.print_help()
        return 2

    try:
        import hid
    except ImportError:
        print("缺少依赖：pip install hid")
        return 2

    devs = list(hid.enumerate(VID, PID))
    print("枚举到 %d 个 %04X:%04X 接口" % (len(devs), VID, PID))
    for d in devs:
        print("  iface=%s usage_page=0x%04X usage=0x%04X path=%s" % (
            d.get("interface_number"), d.get("usage_page") or 0,
            d.get("usage") or 0, d["path"].hex()))
    if not devs:
        print("未枚举到设备：确认线缆是数据线、设备已按住减号键进 DFU、没被官方上位机占用")
        return 1
    if a.path_hex:
        target = [d for d in devs if d["path"].hex() == a.path_hex]
        if not target:
            print("--path-hex 没有匹配项")
            return 1
        devs = target
    if len(devs) > 1:
        print("存在多个接口，请用 --path-hex 指定（优先选 usage_page=0xFF00 的厂商接口）")
        return 1

    h = hid.device()
    h.open_path(devs[0]["path"])
    h.set_nonblocking(0)
    try:
        print("产品串=%s 制造商=%s" % (h.get_product_string(), h.get_manufacturer_string()))
    except Exception:
        pass

    if a.read_only:
        print("\n[只读 %.1fs] 不发送任何数据" % a.seconds)
        end = time.time() + a.seconds
        frames = 0
        while time.time() < end:
            try:
                data = h.read(FRAME + 1, 120)
            except Exception as e:
                print("  read 异常：", e)
                break
            p = parse_frame(data) if data else None
            if not p:
                continue
            frames += 1
            if p[0] == "raw":
                print("  非协议数据 %s" % p[1][:16].hex(" "))
            elif p[0] == "badsum":
                print("  校验失败 %s" % p[1][:16].hex(" "))
            else:
                print("  命令 0x%02X 负载 %dB" % (p[0], len(p[1])))
        h.close()
        if frames == 0:
            print("结论：窗口内 0 帧 —— 静默，符合 DFU 特征（也符合读路径坏掉，需换线/换机复核）")
        else:
            print("结论：有帧上报，若含命令 0x1A 即为普通模式，写入必然失败，需重新进 DFU")
        return 0

    frame = build_frame(3, b"", True)
    print("\n首包 64B 握手帧： %s" % frame.hex(" "))
    t0 = time.time()
    try:
        n = h.write(frame)
    except Exception as e:
        n = -1
        print("  write 抛异常：", e)
    dt = (time.time() - t0) * 1000
    print("  write 返回=%s  用时=%.0fms" % (n, dt))

    if n is not None and n > 0:
        end = time.time() + a.timeout / 1000.0
        got_ack = False
        while time.time() < end:
            try:
                data = h.read(FRAME + 1, 200)
            except Exception:
                data = None
            p = parse_frame(data) if data else None
            if not p:
                continue
            print("  回包：", p[0] if not isinstance(p[0], str) else p[0])
            if not isinstance(p[0], str):
                if p[0] == 2:
                    got_ack = True
                    break
                if p[0] == 1:
                    print("  设备报错，负载 %s" % p[1].hex(" "))
                    break
                if p[0] == 21:
                    print("    日志：%s" % p[1][4:].decode("utf-8", "replace"))
        print("\n结论：" + ("握手成功（写 64 + ACK 2）→ 设备与协议都没问题，问题在手机端 USB 栈"
                          if got_ack else "写成功但无 ACK → 查 IN 端点/读路径，或设备需先建立会话"))
    else:
        hint = "端点被即时拒绝（STALL）：设备没进 DFU，或之前已发过非法包把它挂起 → 拔插重试"
        if dt > a.timeout * 0.8:
            hint = "等到超时：设备 NAK 不收数据 → 主机侧等待/调度问题，加长超时并先排空 IN 管道"
        print("\n结论：" + hint)
    h.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
