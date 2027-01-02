<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/banner-dark.png">
    <img src="docs/banner.png" width="820" alt="Overlap VR">
  </picture>
</p>

<h3 align="center">在 SteamVR 中对齐头显与灯塔（Lighthouse）的坐标系</h3>

<p align="center">头显用自带的相机测量基站，无需 Root 权限或头部追踪器。</p>

<p align="center">
  <a href="https://github.com/k1ssaten/overlap-vr/releases/latest"><img src="https://img.shields.io/github/v/release/k1ssaten/overlap-vr?label=%E7%89%88%E6%9C%AC&style=flat-square&labelColor=16181D&color=3D5AFE" alt="最新版本"></a>
  <img src="https://img.shields.io/badge/%E5%A4%B4%E6%98%BE-PICO%20Space%20Pro-F15A22?style=flat-square&labelColor=16181D" alt="PICO Space Pro">
</p>

<p align="center">
  <a href="https://github.com/k1ssaten/overlap-vr/releases/latest">下载</a> · <a href="docs/first-use.zh-CN.md">首次使用</a> · <a href="docs/troubleshooting.zh-CN.md">故障排查</a> · <a href="docs/privacy.zh-CN.md">数据与隐私</a> · <a href="docs/development/README.md">构建</a>
</p>

<p align="center">
  <a href="README.md">English</a> · <strong>简体中文</strong>
</p>

<p align="center">
  <picture><source media="(prefers-color-scheme: dark)" srcset="docs/pc-synced-dark.zh.png"><img src="docs/pc-synced.zh.png" width="760" alt="电脑端显示「已同步」，房间图标出了基站、头显、手柄和追踪器的位置"></picture>
</p>

## 功能

- 基站只需测量一次。应用会记住看过的房间环境。重启应用或重新佩戴头显后，看向记住的方向，通常几秒内自动恢复对齐，无需看向基站。
- 串流软件重置追踪原点后，自动重新对齐手柄和追踪器。
- 电脑应用显示设备位置、追踪状态和电量，沿用 SteamVR 中设置的佩戴部位，或根据运动轨迹识别腰部和双脚上的追踪器。
- 电脑应用可远程关闭部分无线手柄和追踪器。电脑通过蓝牙开关基站：可随时手动操作，也可启用「基站随 SteamVR 启停」。

## 工作原理

<img src="docs/principle.svg" width="720" alt="左图中同一座基站在两个坐标系中的位置错开，右图中对应的基站位置重合">

蓝色表示头显坐标系，橙色表示 SteamVR 中的 Lighthouse 坐标系。

1. 头显运行两个神经网络。第一个在左相机的彩色图像中检测基站并定位关键点，第二个从左右相机的图像中提取基站外壳轮廓。画面中有多个候选物体时，按检测置信度选出一个，头部朝向或视线可修正选择，再由第二个网络确认。
2. 头显根据镜头参数和曝光时刻的头部位姿，将已知的外壳模型与多视角图像中的轮廓拟合，求出各基站在头显坐标系中的六自由度位姿。
3. 电脑将 SteamVR 或 OpenHouse 的基站列表发给头显。头显将观测结果与列表匹配，把整组基站作为刚体拟合，并用重力方向约束整体的俯仰角和横滚角。
4. 电脑根据匹配的基站位姿，求出从 Lighthouse 到头显坐标系的六自由度刚体变换。再比对两端记录的头部运动，求出从头显到 SteamVR 坐标系的变换。后者仅包含三轴平移和绕竖直轴的旋转。
5. 电脑将两个变换合成后发给 SteamVR 驱动。驱动变换 Lighthouse 基站、手柄和追踪器的位姿，头显位姿保持不变。
6. 测量期间，应用保存墙面和家具的特征点。头显唤醒或应用重启后，应用将画面与这些特征点匹配，恢复基站位置，视野中不需要有基站。匹配区域较小时，结果还须与头显系统的空间地图一致。当前方向没有记录时，需要看向一座基站。定位足够准确时，应用可以记住刚才看过的方向。游戏期间，头显通过短暂观测基站修正追踪漂移。

## 技术栈

| 组件 | 技术 |
|---|---|
| 头显应用 | Kotlin、Compose、PICO Spatial SDK 6.3.4 |
| 端侧推理 | PICO SpatialML、LiteRT。两个网络均优先使用 NPU 或 GPU，CPU 为备用后端。 |
| 电脑应用 | Go 1.27.4、[MyGo](https://github.com/egoist/mygo) |
| SteamVR 驱动 | C++17、OpenVR Driver API |
| 局域网通信 | UDP 发现设备，TCP 传输数据。双方通过 ECDH（P-256）协商密钥，用 HKDF-SHA-256 派生密钥，以 AES-256-GCM 加密消息。 |
| 安装与更新 | Windows 安装程序由 NSIS 生成。MyGo 校验完整更新包或增量包的签名。Android 校验 APK 签名。 |

## 识别模型与构建

[识别模型和 Python 示例](models/README.zh-CN.md)可以在一张图片上标出基站的关键点和外壳轮廓。示例使用与头显应用相同的两个模型。

[构建指南](docs/development/README.md)介绍如何编译电脑端、SteamVR 驱动和头显应用。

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

- 退出 SteamVR 后，运行 `Overlap-VR-1.0.0-setup.exe`。首次使用时，在电脑端 Overlap 中选择「安装驱动」。
- 头显开启 USB 调试并连接电脑后，安装命令为 `adb install -r Overlap-VR-1.0.0-headset.apk`。

[安装说明](docs/first-use.zh-CN.md#安装)包含 USB 调试和 adb 的配置步骤。两端均支持应用内更新。先更新电脑应用，再更新头显应用。

## 使用流程

除第 4 步外，影片左侧为头显（模拟器画面），右侧为电脑。串流期间，左侧为 SteamVR 中的卡片。两侧取自同一次运行，等待处已剪短。

### 1. 连接

<img src="docs/start.zh.webp" width="100%" alt="左侧为头显，右侧为电脑：安装驱动，核对六位数字，开始测量">

在电脑应用中选择「安装驱动」，再打开头显应用。两端的六位数字一致时，在头显中选择「允许」。

### 2. 测量

<img src="docs/measure.zh.webp" width="100%" alt="左侧为头显，右侧为电脑：依次测量两座基站">

选择「开始测量」，看着一座基站左右移动。依次测量至少两座，再选择「完成」。

### 3. 串流

<img src="docs/sync.zh.webp" width="100%" alt="左侧为头显，右侧为电脑：允许后台运行，串流到 SteamVR，完成同步">

如出现后台权限提示，选择「允许后台运行」。串流到 SteamVR 后，看向任意一座基站，直到电脑端显示「已同步」。

### 4. SteamVR 中的卡片

<img src="docs/card.zh.webp" width="720" alt="SteamVR 中的 Overlap 卡片：设备电量和校准">

位置有偏差时，在 SteamVR 仪表盘的 Overlap 卡片中选择「校准」，再看向任意一座基站。影片中的房间和设备为演示数据。

### 5. 重新戴上

<img src="docs/again.zh.webp" width="100%" alt="左侧为头显，右侧为电脑：重新戴上头显，恢复位置">

打开头显应用，环顾四周，位置通常几秒内恢复。如有提示，看向任意一座基站。这时，应用可以记住刚才看过的方向。随后开始串流。增加或移动基站后，需要重新测量。

## 已知限制

- 应用可能将镜中的基站倒影误识别为另一座基站。误识别的基站可在测量时移除。

## 反馈

- **使用中的问题：** 在电脑端「设置」→「反馈」中提交。「附上日志」默认开启，可以关闭。日志不含相机画面。
- **安装问题和功能建议：** 提交到 [GitHub Issues](https://github.com/k1ssaten/overlap-vr/issues/new/choose)，内容公开。

详见[数据与隐私](docs/privacy.zh-CN.md)。

## 许可

代码采用 [MIT](LICENSE)，识别模型和基站外形数据采用 [CC BY-NC-SA 4.0](models/LICENSE)。
