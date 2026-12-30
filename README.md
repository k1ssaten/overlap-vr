<img src="docs/icon.png" width="88" alt="">

# Overlap VR

**中文** | [English](README.en.md)

Overlap VR 将 SteamVR 中 Lighthouse 设备的坐标系与 PICO 头显的坐标系对齐。头显通过双目相机测量基站位姿，无需 Root 权限或头部追踪器。

[下载](https://github.com/k1ssaten/overlap-vr/releases/latest)　[首次使用](docs/first-use.zh-CN.md)　[故障排查](docs/troubleshooting.zh-CN.md)　[数据与隐私](docs/privacy.zh-CN.md)

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/pc-synced-dark.zh.png"><img src="docs/pc-synced.zh.png" width="720" alt="电脑端显示「已同步」，房间图标出了基站、头显、手柄和追踪器的位置"></picture>

## 功能

- 基站只需测量一次。应用重启或头显重新佩戴后，自动恢复对齐。
- 串流软件重置追踪原点后，自动重新对齐手柄和追踪器。
- 电脑应用显示设备位置、追踪状态和电量，沿用 SteamVR 中设置的佩戴部位，或根据运动轨迹识别腰部和双脚上的追踪器。
- 电脑应用可远程关闭部分无线手柄和追踪器。电脑通过蓝牙开关基站：可在 SteamVR 关闭时手动操作，也可启用「基站随 SteamVR 启停」。

## 工作原理

<img src="docs/principle.svg" width="720" alt="左图中同一座基站在两个坐标系中的位置错开，右图中对应的基站位置重合">

蓝色表示头显坐标系，橙色表示 SteamVR 中的 Lighthouse 坐标系。

1. 头显运行两个神经网络。第一个在左相机的彩色图像中检测基站并定位关键点，第二个从左右相机的图像中提取基站外壳轮廓。
2. 头显根据镜头参数和曝光时刻的头部位姿，将已知的外壳模型与多视角图像中的轮廓拟合，求出各基站在头显坐标系中的六自由度位姿。
3. 电脑将 SteamVR 或 OpenHouse 的基站列表发给头显。头显将观测结果与列表匹配，把整组基站作为刚体拟合，并用重力方向约束整体的俯仰角和横滚角。
4. 电脑根据匹配的基站位姿，求出从 Lighthouse 到头显坐标系的六自由度刚体变换。再比对两端记录的头部运动，求出从头显到 SteamVR 坐标系的变换。后者仅包含三轴平移和绕竖直轴的旋转。
5. 电脑将两个变换合成后发给 SteamVR 驱动。驱动变换 Lighthouse 基站、手柄和追踪器的位姿，头显位姿保持不变。
6. 头显唤醒或应用重启后，应用可匹配基站周围的特征点，恢复基站位置。游戏期间，头显通过短暂观测基站修正追踪漂移。

## 技术栈

| 组件 | 技术 |
|---|---|
| 头显应用 | Kotlin、Compose、PICO Spatial SDK 6.3.4 |
| 端侧推理 | PICO SpatialML、LiteRT。两个网络均优先使用 NPU 或 GPU，CPU 为备用后端。 |
| 电脑应用 | Go 1.27.4、[MyGo](https://github.com/egoist/mygo) |
| SteamVR 驱动 | C++17、OpenVR Driver API |
| 局域网通信 | UDP 发现设备，TCP 传输数据。双方通过 ECDH（P-256）协商密钥，用 HKDF-SHA-256 派生密钥，以 AES-256-GCM 加密消息。 |
| 安装与更新 | Windows 安装程序由 NSIS 生成。MyGo 校验完整更新包或增量包的签名。Android 校验 APK 签名。 |

## 系统要求

| 项目 | 要求与测试环境 |
|---|---|
| 头显 | PICO Space Pro，实测系统为 PICO OS 6.4.0 |
| 电脑 | Windows x64，已安装并启动过 SteamVR |
| Lighthouse 基站 | 至少两座。2.0 已在实机上测试，1.0 仅用合成图像测试。 |
| 追踪设备 | 至少一个使用 Lighthouse 定位的手柄或追踪器 |
| 网络 | 头显与电脑位于同一局域网 |
| 串流软件 | 实测使用 PICO Connect |

## 安装

[GitHub Releases](https://github.com/k1ssaten/overlap-vr/releases/latest) 提供电脑和头显两个安装包。

- 退出 SteamVR 后，运行 `Overlap-VR-0.13.5-setup.exe`。首次使用时，在电脑端 Overlap 中选择「安装驱动」。
- 头显开启 USB 调试并连接电脑后，安装命令为 `adb install -r Overlap-VR-0.13.5-headset.apk`。

[安装说明](docs/first-use.zh-CN.md#安装)包含 USB 调试和 adb 的配置步骤。两端均支持应用内更新。先更新电脑应用，再更新头显应用。

## 使用流程

头显（模拟器画面）

<img src="docs/guide.zh.webp" width="720" alt="头显中的测量引导：寻找基站，看着基站左右移动，寻找下一座基站，测量完成">

电脑

<img src="docs/guide-pc.zh.webp" width="720" alt="电脑窗口中的同一过程：安装驱动，核对六位数字，两座基站依次出现，串流到 SteamVR，最后显示「已同步」">

1. 串流前，在头显应用中选择「开始测量」。面向基站左右移动，依次测量至少两座基站。
2. 选择「完成」返回主窗口。如出现后台权限提示，选择「允许后台运行」。
3. 首次连接电脑应用时，核对两端显示的六位数字。一致后，在头显中选择「允许」。
4. 开始串流到 SteamVR 后，看向任意一座基站。电脑端显示「已同步」时，对齐完成。

## 已知限制

- 应用可能将镜中的基站倒影误识别为另一座基站。
- 基站的蓝牙开关、无线设备关机、沿用 SteamVR 中的佩戴部位，以及双脚追踪器的识别尚未在实机上测试。

## Beta 测试与反馈

Overlap VR 目前处于 Beta 测试阶段。待功能和稳定性经过充分验证后，我们将开放项目源代码。

由于每个人的房间布局、基站安装方式和设备组合都不尽相同，我们还需要更多真实使用场景的反馈。无论是影响正常使用的问题、偶尔出现的异常，还是觉得某个操作不够顺手，甚至是希望增加的新功能，都欢迎告诉我们。哪怕只遇到过一次，也可能帮助我们发现此前没有覆盖到的情况。

- **问题反馈**　通过电脑端「设置」→「反馈」提交。「附上日志」默认开启，可以关闭。
- **安装问题和功能建议**　欢迎在 [GitHub Issues](https://github.com/k1ssaten/overlap-vr/issues/new/choose) 中提出，内容公开。

诊断日志仅在你主动提交时发送，发送前会进行脱敏处理，不包含相机画面。提交的日志仅用于问题排查和产品改进，不会对外公开。具体内容请参阅[数据与隐私](docs/privacy.zh-CN.md)。
