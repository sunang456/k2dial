# AI 生成声明 / AI-Generated Content Disclaimer

## 中文

本项目的**全部代码、文档、界面与图标由 AI（大语言模型）辅助生成**。人类在这一过程中承担的是提出需求、描述设备行为、真机测试并反馈错误。也就是说：这里的实现不是由熟练的安卓/USB 开发者逐行编写和评审出来的。

请据此评估以下风险：

1. **可能存在漏洞**。包括但不限于：内存与缓冲区边界、USB 传输异常与超时、并发与设备热插拔、异常状态下的错误恢复、安卓版本差异与权限适配。
2. **可能存在错误**。协议字段、Flash 地址、扇区计算、RGB565 编码等常量是依据实测与逆向记录整理而来，AI 有可能推导出看似合理但实际错误的取值；不同硬件版本之间也可能存在差异。
3. **未覆盖的边界情况**。例如设备在写入中途断电、被拔线、进入异常模式，或写入非标准尺寸的图片数据。
4. **烧录具有破坏性**。本工具直接擦写设备 Flash。使用前请先备份原始数据，理解「参数 / 背景 / 开机图案」各自的地址与长度，不要混用尺寸，不要对非 K2 的设备使用。**写坏设备、数据丢失等后果由使用者自行承担。**
5. **不适合生产环境**。不建议直接用于商业交付、批量产线或对可靠性有要求的场景。企业与团队使用前应自行做代码审计与充分测试。

本项目按 MIT 协议「按原样」提供，不附带任何明示或暗示的担保。MIT 的免责条款在这里是完整适用的。

发现 bug 或有更准确的设备信息，欢迎开 Issue 或提 PR —— 这类反馈恰恰是当前实现最需要的部分。

## English

All source code, documentation, UI and icons in this project were **generated with the help of AI (large language models)**. A human defined the requirements and ran real-device tests, but this code was not written or reviewed line by line by an experienced Android/USB developer.

Therefore: expect possible bugs (buffer boundaries, USB error/timeout handling, hot-plug, platform differences), possible incorrect constants (protocol fields, flash addresses, sector math, RGB565 encoding), and untested edge cases.

**Flashing is destructive.** This tool erases and writes the device flash. Back up first, verify the resource addresses and sizes, and never use it on hardware other than the WITRN K2. You are responsible for any bricked device or data loss.

Not recommended for production, commercial delivery, or any reliability-critical use without independent audit and testing.

Provided "AS IS", without warranty of any kind, as stated in the MIT License.
