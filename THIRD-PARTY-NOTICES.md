# K2Dial 第三方组件与许可声明（THIRD-PARTY-NOTICES）

K2Dial 本体采用 MIT 协议。本项目**运行时不包含任何第三方库**，仅使用 Android 平台自带 API
（`android.hardware.usb.*`、`android.webkit.*`、`org.json`）。

以下组件仅出现在构建链与 PC 端辅助脚本/视频制作流程中，不进入 APK。

## 构建链

| 组件 | 许可 | 用途 |
|---|---|---|
| Android SDK Build-Tools（aapt2, d8, zipalign, apksigner） | Apache License 2.0 | 资源编译、dex、对齐、签名 |
| Android Platform（android.jar，API 34） | Apache License 2.0 | 编译期 classpath |
| OpenJDK（javac/keytool） | GPL-2.0 with Classpath Exception | Java 编译与签名密钥 |

> 说明：以 SDK 工具编译产生的字节码/资源属你的作品，不受上述许可的衍生要求约束；
> GPLv2+CEP 不会传染到你编译出的程序。

## PC 端辅助脚本（`06-artifacts/`）

| 组件 | 许可 | 用途 |
|---|---|---|
| hidapi / Python `hid` 绑定 | BSD-3-Clause / GPL-3.0 / 原 HIDAPI 许可（三选一） | USB HID 帧取证与探针 |

本项目仅 `import` 使用，未复制、修改或再分发其源码。

## 视频制作流程（不随 App 分发）

| 组件 | 许可 | 用途 |
|---|---|---|
| FFmpeg | LGPL-2.1-or-later（本项目使用的构建） | 帧序列合成与音频混音 |
| Playwright（microsoft/playwright） | Apache-2.0 | 驱动 Chromium 逐帧截图 |
| Chromium | BSD-3-Clause 及第三方许可 | 渲染宿主 |
| edge-tts（rany2/edge-tts） | GPL-3.0 | 旁白语音合成 |
| NumPy | BSD-3-Clause | BGM 波形合成 |
| Noto Sans CJK SC | SIL Open Font License 1.1 | 视频内文字排版 |
| Python 3 | PSF License | 脚本运行环境 |

> 上述 GPL 组件均以独立进程方式调用（不链接、不再分发源码），
> 其产物（mp4、wav、png）不构成 GPL 衍生作品。
> 若以 GPL 版 FFmpeg 分发二进制，需同时提供其源码或书面报价，本项目不分发。

## 不在本仓库中的内容

- 维简 WITRN 的固件、官方编辑软件（K2 Picture update 1.1）及其任何二进制；
- 第三方作者的成品表盘（.bmp / .k2pic / .pic）及其截图；
- 任何历史构建产物（`.apk`、`.idsig`）与签名密钥库。

表盘文件格式（400 B 参数表、240×240 BMP、RGB565 背景 115208 B）信息来自对
公开导出文件与设备 USB 通信的观察，仅用于实现互操作性，不包含任何官方代码。
