# MagicDex

在手机上跑起一套类三星 DeX 的桌面模式——不需要底座、不需要电脑、不需要 root。

A Samsung DeX–style desktop on your phone — no dock, no computer, no root.

**[中文](#中文) · [English](#english)**

![MagicDex 桌面：自绘壁纸与图标网格、任务栏、带标题栏的应用窗口](docs/images/desktop.png)

---

<a name="中文"></a>

## 中文

### 这是什么

MagicDex 在手机内部创建一块隐藏的虚拟显示器，让应用以**自由窗口**的形式跑在上面，
再把整块桌面投到外接屏（或眼镜）上，同时提供完整的鼠标 / 键盘交互。
画面由系统直接合成到外接屏的 Surface 上——没有视频编码 / 解码，也不走视频流，
刷新率和延迟跟外接屏直通，4K 也不额外吃 CPU。

#### 致敬与来源

本项目基于 [**sam1am/localdex**](https://github.com/sam1am/localdex) 二次开发。

上游实现了最关键、也最难的一步：在设备自身通过无线调试建立 ADB 连接，以 shell 身份
启动服务端、创建虚拟显示器并强制为自由窗口模式。**没有上游的工作就没有这个项目。**

MagicDex 在其之上补了一整套桌面外壳，并把显示链路换成了零编解码直连：
自己的 shell 助手（`tf.Helper`）持有虚拟显示器，系统合成结果直接落到外接屏的 Surface 上。

- 桌面本身（壁纸、图标网格、任务栏、应用抽屉）
- 桌面小组件（AppWidgetHost）与应用快捷方式混排，长按增删、拖动换位
- 窗口管理（标题栏、拖动、边缘缩放、最大化、边缘吸附、关闭、最小化、真全屏）
- 触摸板输入引擎（单指移动 / 点击、双指滚动、右键、长按拖窗、抖动与抬手抑制）
- 外接鼠标（相对移动、按键、滚轮）与物理键盘转发

### 适用范围与测试情况

MagicDex 不依赖三星专属功能，用的都是 Android 框架自带的机制：虚拟显示器、
自由窗口、`am` / `wm` 命令、无线调试配对。**不需要 root，也不需要专门的底座**；
外接屏不是必须的——接 DP Alt Mode 显示器 / 眼镜就投到外接屏，没有外接屏也能
直接在手机上用这块桌面。

适用面：**Android 11 及以上**（要有无线调试配对），且系统支持「虚拟显示器 + 自由窗口」
的机型；原生 / 类原生系统最稳。不同厂商 ROM 对虚拟屏上自由窗口和窗口管理命令的支持
程度不同，其他机型可能能用但细节要适配。

已在 **Galaxy Z Flip5（美版，One UI 9）** 上开发并实测。**输入手感阈值是按 Flip5 的
触摸面板实测调出来的**（见"已知限制"第 5 条），换机型后可能需要重新标定。

### 功能

- **桌面外壳**：壁纸、应用图标网格、桌面小组件与应用快捷方式混排（可拖动位置、长按增删）、
  居中任务栏（应用去重）、应用抽屉、时钟与日期。
- **窗口**：标题栏拖动、四边与四角缩放、最大化（□）、真全屏（⛶）、
  拖到左右边缘吸附半屏、拖到顶部最大化、关闭（✕）、最小化（—）。
  真全屏是「全屏档」：进入后桌面和当时所有可见窗口一起进全屏层，同一时间只有一个全屏；
  Esc 或再点 ⛶ 整档退回窗口。
- **触摸板**：单指移动指针 / 点击，双指滚动，双指轻点右键，
  标题栏长按拖窗，双击标题栏最大化 / 还原。
- **外接鼠标**：相对移动（指针捕获）、左右键、滚轮；屏幕方向跟随系统自动旋转。
- **物理键盘**：全部按键转发进桌面，Esc 退出全屏。
- **显示规格**：跟随外接屏 / 1920×1080 / 2560×1440 / 3840×2160，DPI 可调。
  画面由系统直接合成到外接屏的显示层上（零编解码，没有视频流），刷新率原样直通。
- **合盖使用**：会话启动后合上手机，外屏整屏变成触摸板（见下）。

### 合盖使用：外屏就是触摸板

这是日常最顺手的用法——展开手机启动会话，然后合盖：

- 外接屏继续显示桌面，手机**外屏整屏都是触摸板**；
- 单指点按 = 单击，双指滑动 = 滚轮，双指长按 = 呼出键盘；
- 外屏默认黑屏省电，呼出键盘时自动点亮；
- 底部按钮：键盘 / Win / 桌面 / 触板 / 鼠标 / ✕（停止会话）。

![触摸板界面：整屏都是触摸板，底部是 键盘 / Win / 桌面 / 触板 / 鼠标 / ✕（停止会话）；合盖后在手机外屏上显示同一个界面](docs/images/cover-touchpad.png)

外接屏上的指针就是由这块外屏的触摸驱动的，抖动与抬手抑制那套逻辑（见"已知限制"第 5 条）
调的就是这条路。

> 注意：会话不能在合盖状态下**启动**——折叠时系统会把所有界面重定向到外屏，
> 虚拟显示器开不起来。必须先展开手机启动，再合盖。

### 使用

1. 安装 APK。
2. 打开**开发者选项**（设置 → 关于手机 → 软件信息 → 连点「版本号」7 次）。
3. 打开 MagicDex，按界面上的三步清单走：
   - 允许通知（用来输入配对码）；
   - 点「开始配对」，应用会跳到开发者选项 → 无线调试 →「使用配对码配对设备」，
     把 6 位配对码填进 MagicDex 通知的回复框；
   - 配对是一次性的，之后选好显示规格点「启动外接屏」。
4. 首次配对成功后，应用会通过自己的 ADB shell 给自己授予 `WRITE_SECURE_SETTINGS`，
   这样重启或换网络后它能自己把无线调试重新打开。

### 已知限制

1. **真全屏（⛶）是「全屏档」整进整出。** 这台 ROM 上自由窗口永远压在普通全屏之上，
   窗口和全屏混着放必然乱序，所以进入全屏时桌面和当时所有可见窗口会一起切到全屏层
   （`wm shell desktopmode moveTaskOutOfDesk`）。档内不能最小化单个窗口、同一时间只能有一个
   全屏应用；按 Esc 或再点 ⛶ 会整档退回窗口。没有 hand-off activity 的应用（如 Chrome）
   退出 / 重进全屏时会新建任务重新加载一次；B 站等有 hand-off 的可以原地退出。
   可逆的「铺满但仍是窗口」请用 □ 最大化。
2. **部分应用在窗口模式下会禁用自己的全屏按钮。** 应用一旦判定自己处于多窗口环境就会这么做
   （例如 B 站的播放器全屏按钮在自由窗口下没有任何响应），只有进入全屏档后才可用。
3. **合盖状态无法启动**（Flip 机型）：折叠时系统会把所有界面重定向到外屏，
   虚拟显示器开不起来，需要展开手机。
4. **音频留在手机**，不会走会话。
5. **触摸板阈值按 Flip5 实测标定。** 抖动用「方向一致性」判据过滤
   （`Controller.kt` 的 `PAD_DIRECTIONALITY`），抬手尾巴用 `PAD_TAIL_STEP` /
   `PAD_TAIL_SHRINK` / `PAD_TAIL_FRAMES`。换机型后若仍有抖动，把
   `Controller.kt` 里的 `padTraceOn` 改成 `true`，滑几次后
   `adb logcat -s PadTrace` 就能看到每一帧的位移、方向比和处理结果，据此调参。
6. **一次只能开一个会话。**

### 构建

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

如果安装被拦（`INSTALL_FAILED_VERIFICATION_FAILURE`）：

```
adb shell settings put global verifier_verify_adb_installs 0
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put global verifier_verify_adb_installs 1
```

### 目录

- `app/src/main/java/com/magicdex/desktop/` —— 桌面外壳与窗口管理（`DesktopController`、
  `DexShell`、`DesktopOverlayView`）
- `app/src/main/java/com/magicdex/scrcpy/` —— 控制消息与输入引擎（scrcpy 控制协议格式，`ScrcpySession` / `Controller`）
- `helper/` —— shell 助手源码（`tf.Helper`：直连虚拟屏 + 输入注入），`helper/build.sh` 打包成 `app/src/main/assets/magicdex-helper.jar`
- `contracts/touchpad-ux/SPEC.md` —— 触摸板与桌面交互的契约文档
- `docs/TECHNICAL.md` —— 原理说明（源自上游 localdex）

### 依赖与致谢

- [libadb-android](https://github.com/MuntashirAkon/libadb-android)：无线调试配对、持久
  ADB 连接与 shell 流（ADB 封装移植自 [anyapk](https://github.com/sam1am/anyapk)）
- [scrcpy](https://github.com/Genymobile/scrcpy)（Apache-2.0）：控制消息格式与输入注入
  逻辑移植自其服务端实现；APK 已不再打包 scrcpy-server
- [sam1am/localdex](https://github.com/sam1am/localdex)：本项目的代码基础（无线调试
  配对流程、会话框架与最初的显示链路）

### 协议

MIT，见 [LICENSE](LICENSE)。上游 [sam1am/localdex](https://github.com/sam1am/localdex)
未声明开源协议，本项目在其基础上二次开发并以 MagicDex 之名发布，LICENSE 中同时保留了上游的署名。
输入注入与虚拟屏创建部分移植自 scrcpy 服务端，遵循 Apache-2.0 许可
（https://www.apache.org/licenses/LICENSE-2.0）。

---

<a name="english"></a>

## English

### What it is

MagicDex creates a hidden virtual display inside the phone, lets apps run on it as
**freeform windows**, mirrors that whole desktop onto an external screen (or glasses),
and provides full mouse / keyboard interaction. The system composites the desktop
straight onto the external screen's surface — no video encoder / decoder and no video
stream, so refresh rate and latency pass through and 4K costs no extra CPU.

#### Credits

This project is a derivative of [**sam1am/localdex**](https://github.com/sam1am/localdex).

Upstream solved the hard part: establishing an ADB connection to the device itself over
wireless debugging, starting a shell-side server, creating a virtual display and forcing
it into freeform windowing mode. **This project would not exist without that work.**

MagicDex adds a complete desktop shell on top of it and replaced the display path with a
zero-transcode one: its own shell helper (`tf.Helper`) owns the virtual display and the
system composites it directly into the external screen's Surface.

- the desktop itself (wallpaper, icon grid, taskbar, app drawer)
- desktop widgets (AppWidgetHost) mixed with app shortcuts; drag to rearrange,
  long-press to add / remove
- window management (title bars, dragging, edge resizing, maximise, edge snapping,
  close, minimise, true fullscreen)
- a touchpad input engine (one-finger move / click, two-finger scroll, right click,
  long-press window drag, jitter and lift-off suppression)
- external mouse (relative motion, buttons, wheel) and physical keyboard forwarding

### Scope & tested on

MagicDex relies only on stock Android framework mechanisms (virtual displays, freeform
windows, `am` / `wm` shell commands, wireless-debugging pairing) — nothing
Samsung-specific, no root, no dock. An external screen is optional: with a DP Alt Mode
display / glasses the desktop goes there, without one it runs right on the phone.

Requirements: **Android 11+** (wireless debugging pairing) and a system that supports
virtual displays + freeform windows — stock / near-AOSP ROMs are the safest bet. Vendor
ROMs differ in how much freeform-on-virtual-display and window shell commands they
support, so other devices may work with some rough edges.

Developed and tested on a **Galaxy Z Flip5 (US model, One UI 9)**. The input feel
thresholds were tuned against the Flip5's touch panel (see limitation 5 below), so other
devices may need recalibration.

### Features

- **Desktop shell**: wallpaper, app icon grid, desktop widgets mixed with app shortcuts
  (drag to rearrange, long-press to add / remove), centred taskbar (one icon per app),
  app drawer, clock and date.
- **Windows**: title-bar dragging, edge and corner resizing, maximise (□),
  true fullscreen (⛶), snap to left / right half by dragging to an edge, maximise by
  dragging to the top, close (✕), minimise (—). True fullscreen is a "fullscreen tier":
  the desktop and every visible window move into the fullscreen layer together, only one
  app is fullscreen at a time, and Esc / ⛶ takes the whole tier back to windows.
- **Touchpad**: one finger moves the pointer / clicks, two fingers scroll, two-finger tap
  is a right click, long-press a title bar to drag a window, double-click it to
  maximise / restore.
- **External mouse**: relative motion (pointer capture), buttons, wheel; orientation
  follows the system auto-rotate.
- **Physical keyboard**: every key is forwarded into the desktop; Esc leaves fullscreen.
- **Display spec**: follow the external screen / 1920×1080 / 2560×1440 / 3840×2160,
  with adjustable DPI. The system composites the virtual display straight onto the
  external screen's surface — no encoder, decoder or video stream, and the panel's
  refresh rate passes through untouched.
- **Folded use**: once a session is running, close the phone and its cover screen becomes
  a full-screen touchpad (see below).

### Folded: the cover screen is the touchpad

This is the most comfortable way to use it day to day — start a session with the phone
unfolded, then close it:

- the external screen keeps showing the desktop while the phone's **cover screen becomes
  a full-screen touchpad**;
- one-finger tap = click, two-finger slide = scroll, two-finger long-press = keyboard;
- the cover screen stays black to save power and lights up when the keyboard is summoned;
- bottom buttons: keyboard / Win / desktop / touchpad / mouse / ✕ (stop the session).

![Touchpad mode: the whole screen is a touchpad, with keyboard / Win / desktop / touchpad / mouse / ✕ (stop) along the bottom; the same UI shows on the cover screen when folded](docs/images/cover-touchpad.png)

The pointer on the external screen is driven by touches on that cover screen — the jitter
and lift-off suppression described in limitation 5 was tuned on exactly this path.

> Note: a session cannot be **started** while folded — folded, the system reroutes every
> UI to the cover display, so the virtual display never comes up. Unfold, start, then close.

### Setup

1. Install the APK.
2. Enable **Developer options** (Settings → About phone → Software information →
   tap *Build number* 7 times).
3. Open MagicDex and follow the three-step checklist:
   - allow notifications (used to enter the pairing code);
   - tap **开始配对 / Start Pairing** — the app jumps to Developer options →
     Wireless debugging → *Pair device with pairing code*; type the 6-digit code into
     the reply field of the MagicDex notification;
   - pairing is one-time; afterwards pick a display spec and tap
     **启动外接屏 / Start**.
4. After the first successful pairing the app grants itself `WRITE_SECURE_SETTINGS` over
   its own ADB shell, so it can switch wireless debugging back on after a reboot or a
   network change.

### Known limitations

1. **True fullscreen (⛶) is an all-in / all-out "fullscreen tier".** On this ROM freeform
   windows always sit above plain fullscreen tasks, so mixing the two layers breaks the
   z-order. Entering fullscreen therefore moves the desktop and every visible window into
   the fullscreen layer together (`wm shell desktopmode moveTaskOutOfDesk`). Inside the
   tier you cannot minimise a single window and only one app is fullscreen at a time;
   Esc or ⛶ moves the whole tier back to windows. Apps without a hand-off activity
   (e.g. Chrome) reload once as a new task when leaving / re-entering fullscreen;
   Bilibili and similar apps hand off in place. For a reversible "fill the screen but
   stay a window", use □ maximise.
2. **Some apps disable their own fullscreen button in windowed mode.** They do this as
   soon as they detect a multi-window environment (Bilibili's player fullscreen button,
   for example, does nothing in a freeform window). It only works in the fullscreen tier.
3. **Cannot start while folded** (Flip devices): folded, the system reroutes every UI to
   the cover display, so the virtual display never comes up. Unfold the phone first.
4. **Audio stays on the phone**; it is not routed through the session.
5. **Touchpad thresholds are calibrated on the Flip5.** Jitter is filtered by a
   directionality test (`PAD_DIRECTIONALITY` in `Controller.kt`); the lift tail uses
   `PAD_TAIL_STEP` / `PAD_TAIL_SHRINK` / `PAD_TAIL_FRAMES`. If another device still
   jitters, set `padTraceOn` to `true` in `Controller.kt`, move the pointer a few times,
   and `adb logcat -s PadTrace` will show per-frame travel, the directionality ratio and
   what each frame was classified as — tune from there.
6. **One session at a time.**

### Building

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

If the install is blocked with `INSTALL_FAILED_VERIFICATION_FAILURE`:

```
adb shell settings put global verifier_verify_adb_installs 0
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put global verifier_verify_adb_installs 1
```

### Layout

- `app/src/main/java/com/magicdex/desktop/` — desktop shell and window management
  (`DesktopController`, `DexShell`, `DesktopOverlayView`)
- `app/src/main/java/com/magicdex/scrcpy/` — control messages and input engine
  (scrcpy control-protocol format, `ScrcpySession` / `Controller`)
- `helper/` — shell helper source (`tf.Helper`: owns the virtual display and injects
  input), `helper/build.sh` packages it into `app/src/main/assets/magicdex-helper.jar`
- `contracts/touchpad-ux/SPEC.md` — the touchpad / desktop interaction contract
- `docs/TECHNICAL.md` — how it works (from upstream localdex)

### Dependencies & credits

- [libadb-android](https://github.com/MuntashirAkon/libadb-android): wireless-debugging
  pairing, the persistent ADB connection and shell streams (the ADB wrapper is ported
  from [anyapk](https://github.com/sam1am/anyapk))
- [scrcpy](https://github.com/Genymobile/scrcpy) (Apache-2.0): the control message format
  and input-injection logic are ported from its server; the APK no longer bundles
  scrcpy-server
- [sam1am/localdex](https://github.com/sam1am/localdex): the code base this project
  derives from (pairing flow, session framework, original display path)

### License

MIT — see [LICENSE](LICENSE). Upstream [sam1am/localdex](https://github.com/sam1am/localdex)
carries no license file; this project is a derivative published under the MagicDex name,
and the LICENSE keeps the upstream attribution. Input injection and virtual-display setup
are ported from the scrcpy server and remain under the Apache-2.0 license
(https://www.apache.org/licenses/LICENSE-2.0).
