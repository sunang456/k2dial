# K2Dial

给 **WITRN 维简 K2 电压电流表**做自定义表盘的安卓工具：在手机上可视化排布读数、导入底图与开机图案，再用 OTG 线直接烧进设备，不用电脑、不用官方上位机。

> 非官方项目。与 WITRN / 维简 官方无任何关联，仅为第三方爱好者工具。烧录涉及设备存储写入，风险自负。

> [!WARNING]
> **本项目代码、文档与界面由 AI 辅助生成**，可能存在漏洞、未覆盖的边界情况、或与设备实际行为不符之处。烧录会直接擦写设备 Flash，请先备份原始数据并自行评估风险。详见 [AI 生成声明](DISCLAIMER.md)。

![icon](docs/images/icon.png)

![cover](docs/images/cover.jpg)

## 功能

- **可视化编辑器**：240×240 表盘画布，逐条编辑读数（电压 / 电流 / 功率 / 温度 / 容量等 17 项），可拖动定位、改字体（7 档内置字体）、改颜色、调小数位
- **字体面板**：单独一页预览 7 档固件内置字体（S7/M12/D15/D18/D28/Bh36/D36）的 240×240 效果，并可一键套用到任意元素；K2 字体在固件内，没有独立字库分区，字体编号随 400 字节表盘参数一起写入
- **背景图**：导入图片自动转 RGB565，支持铺满裁剪 / 完整留边 / 拖动定位 / 缩放
- **开机图案**：235×235 开机画面单独编辑与烧录，可从图片生成，也可直接导入设备原始 110458 字节数据原样写回
- **主界面左右滑**：左页看表盘效果，右页看开机画面效果
- **直连烧录**：OTG 接 K2，走 USB-HID 直连，全流程「备份 → 擦除 → 写入 → 读回逐字节比对」，失败不静默
- **一次会话写多份**：参数 + 背景 + 开机图整批连续写，只在最后退出烧录模式，避免设备中途重启导致后续失败
- **参数文件互转**：可导入/导出官方 `.pic`（400 字节）与 `.k2img`（115208 字节）
- **内置日记**：每次写入的时序、速率、备份文件名、逐字节校验结果都记在应用内，排障时可直接复制

## 支持设备

| 项 | 值 |
|---|---|
| 设备 | WITRN 维简 K2（USB 电压电流表） |
| USB ID | VID `0x0716` / PID `0x5060` |
| 连接方式 | OTG 线直连手机，设备需先按住 DFU 键上电进入烧录模式 |
| 安卓版本 | 5.0 (API 21) 及以上 |

### Flash 资源表

| 资源 | 地址 | 长度 | 扇区 | 尺寸 |
|---|---|---|---|---|
| 表盘参数 | `0x080E4000` | 400 B | 1 | — |
| 表盘背景 | `0x080C6800` | 115208 B | 57 | 240×240 RGB565 |
| 开机图案 | `0x080E4800` | 110458 B | 54 | 235×235 RGB565 |

扇区 2048 B，数据首尾均有 `0xA55AA55A` 标记。写入按整扇区覆盖，未用到的尾部字节从设备备份中保留。

## 从源码构建

依赖：JDK 17、Android SDK（`build-tools/34.0.0` + `platforms/android-34`）、`zip`。

```bash
git clone https://github.com/<your-name>/k2dial.git
cd k2dial

export SDK="$HOME/Android/Sdk"          # 你的 SDK 路径
export JAVA_HOME=/path/to/jdk17
export PATH="$JAVA_HOME/bin:$PATH"

# 签名材料放在仓库外，只通过环境变量传入
export KS_PATH=/path/outside/repo/k2dial-release.keystore
export KS_PASS='你的密钥库口令'
export KS_KEY_PASS='你的私钥口令'        # 可省略，默认同 KS_PASS
export KS_ALIAS=k2dial                  # 默认 k2dial

VERSION=0.22.0 VERSION_CODE=53 bash build.sh
```

产物为 `k2dial-<VERSION>.apk`。脚本不包含任何密钥或口令，缺少 `KS_PASS` 会直接报错退出。

首次自建密钥库（**不要提交到仓库**）：

```bash
keytool -genkeypair -keystore k2dial-release.keystore -alias k2dial \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Your Name, OU=App, O=Your Org, C=CN"
```

## 使用流程

1. K2 按住 **DFU 键**上电，进烧录模式
2. OTG 线接手机，App 里点「连接」，授权 USB 访问
3. 编辑表盘 / 导入图片 / 导入开机图案
4. 点「一键写入」：参数 → 背景 → 开机图案依次写入，每段写完全量读回比对
5. 写完成功后设备自动重启，退出烧录模式，进设置打开主题屏

只想改一项时，用对应的单项按钮（只写参数 / 只写背景 / 只写开机图案）；单项写完设备同样会重启，改另一项需要重新进 DFU。

## 项目结构

```
app/
  AndroidManifest.xml
  src/com/marvis/k2dial/
    MainActivity.java    WebView 宿主、桥接、写入事务编排
    K2Usb.java           USB-HID 设备枚举与端点通信
    K2Protocol.java      命令封装（cmd3/4/5/22/23、擦除、写内存、读回）
    K2Resource.java      资源表、扇区合并、校验、进度回调
  assets/editor.html     全部界面与编辑逻辑（单文件，无外部依赖）
  res/                   图标、USB 设备过滤、清单资源
build.sh                 纯命令行构建（aapt2 / javac / d8 / zipalign / apksigner）
tools/k2-hid-probe.py    PC 端 HID 探测脚本，用于排查连接与端点问题
```

## 运行时依赖：零

APK 内不含任何第三方库，四个 Java 文件只 import Android 平台 API 和 `org.json`。界面是一个手写的单文件 HTML，没有前端框架、没有 CDN。

构建链用的 aapt2 / d8 / zipalign / apksigner 均属 Android SDK（Apache-2.0），只在构建期运行，不进入产物。第三方组件与许可详见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

## 已知限制

- 只支持 K2；同厂其他型号地址与长度不同，直接套用会写坏数据
- 字体为固件内置 7 档点阵字库，不能单独导入/替换字体文件，只能为每个元素选择字体（随表盘参数 .pic 写入）
- 开机图案是 235×235，表盘底图是 240×240，两者不可混用
- 设备写入必须真机验证，模拟器/桌面无法测试
- 读回校验失败时会中断并提示出错偏移，此时设备已写入部分数据，需要重进 DFU 重写

## 许可

[MIT](LICENSE) © 2026 Marvis

## 致谢

- 协议与资源布局的逆向分析、真机验证过程中的排障记录
- 图标与界面全部自制，不含第三方素材

## AI 生成声明

本项目的全部代码、文档、界面与图标均由 **AI（大语言模型）辅助生成**，人类主要负责提出需求、描述设备行为、真机测试并反馈错误。它不是由熟练开发者逐行编写与评审的产物，因此**可能存在漏洞、逻辑错误或未覆盖的边界情况**；烧录又是破坏性操作，写坏设备或数据丢失的后果需使用者自行承担。

完整体说明与英文版见 [DISCLAIMER.md](DISCLAIMER.md)。项目按 MIT 协议「按原样」提供，不附带任何担保。
