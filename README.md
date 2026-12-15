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

#### 致敬与来源

本项目基于 [**sam1am/localdex**](https://github.com/sam1am/localdex) 二次开发。

上游实现了最关键、也最难的一步：在设备自身通过无线调试建立 ADB 连接、推送 scrcpy-server、
创建虚拟显示器并强制为自由窗口模式。**没有上游的工作就没有这个项目。**

MagicDex 在其之上补了一整套桌面外壳：

- 桌面本身（壁纸、图标网格、任务栏、应用抽屉）
- 窗口管理（标题栏、拖动、边缘缩放、最大化、边缘吸附、关闭、最小化、真全屏）
- 触摸板输入引擎（单指移动 / 点击、双指滚动、右键、长按拖窗、抖动与抬手抑制）
- 外接鼠标（相对移动、按键、滚轮）与物理键盘转发

### 测试情况

在 **Galaxy Z Flip5（美版，One UI 9）** 上开发并测试。

原理不依赖 Flip5 的专属硬件，其他支持「虚拟显示器 + 自由窗口」的 Android 机型理论上可用。
但**输入手感阈值是按 Flip5 的触摸面板实测调出来的**（见"已知限制"第 5 条），
其他机型可能需要重新标定。

### 功能

- **桌面外壳**：壁纸、应用图标网格、任务栏、应用抽屉、时钟。
- **窗口**：标题栏拖动、四边与四角缩放、最大化（□）、真全屏（⛶）、
  拖到左右边缘吸附半屏、拖到顶部最大化、关闭（✕）、最小化（—）。
- **触摸板**：单指移动指针 / 点击，双指滚动，双指轻点右键，
  标题栏长按拖窗，双击标题栏最大化 / 还原。
- **外接鼠标**：相对移动、左右键、滚轮；接上鼠标后界面自动转横屏。
- **物理键盘**：全部按键转发进桌面，Esc 退出全屏。
- **显示规格**：跟随外接屏 / 1920×1080 / 2560×1440 / 3840×2160，DPI 可调。
  画面由系统直接合成到外接屏的显示层上（零编解码，没有视频流），刷新率原样直通。
- **合盖使用**：会话启动后合上手机，外屏整屏变成触摸板（见下）。

### 合盖使用：外屏就是触摸板

这是日常最顺手的用法——展开手机启动会话，然后合盖：

- 外接屏继续显示桌面，手机**外屏整屏都是触摸板**；
- 单指点按 = 单击，双指滑动 = 滚轮，双指长按 = 呼出键盘；
- 外屏默认黑屏省电，呼出键盘时自动点亮；
- 底部按钮：键盘 / Win 键盘 / 桌面 / 速度 / ✕（停止会话）。

![合盖后的外屏：整屏触摸板，底部是键盘 / Win 键盘 / 桌面 / 速度 / 停止](docs/images/cover-touchpad.png)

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

1. **真全屏（⛶）是单向门。** 进入真全屏后，本 ROM 上没有任何办法把任务切回自由窗口
   （`am task resize` / `am task resizeable` / `moveTaskToDesk` / `createDesk` 全部无效或未实现），
   要回窗口只能关闭应用后从任务栏重开。可逆的「铺满但仍是窗口」请用 □ 最大化。
2. **部分应用在窗口模式下会禁用自己的全屏按钮。** 应用一旦判定自己处于多窗口环境就会这么做
   （例如 B 站的播放器全屏按钮在自由窗口下没有任何响应），只有进入真全屏后才可用。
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

### 依赖

- [libadb-android](https://github.com/MuntashirAkon/libadb-android)（ADB 层移植自
  [anyapk](https://github.com/sam1am/anyapk)）
- [scrcpy](https://github.com/Genymobile/scrcpy)（控制消息格式与注入逻辑参考其服务端实现）

### 协议

MIT，见 [LICENSE](LICENSE)。上游 [sam1am/localdex](https://github.com/sam1am/localdex)
未声明开源协议，本项目在其基础上二次开发并以 MagicDex 之名发布，LICENSE 中同时保留了上游的署名。

---

<a name="english"></a>

## English

### What it is

MagicDex creates a hidden virtual display inside the phone, lets apps run on it as
**freeform windows**, mirrors that whole desktop onto an external screen (or glasses),
and provides full mouse / keyboard interaction.

#### Credits

This project is a derivative of [**sam1am/localdex**](https://github.com/sam1am/localdex).

Upstream solved the hard part: establishing an ADB connection to the device itself over
wireless debugging, pushing the scrcpy server, creating a virtual display and forcing it
into freeform windowing mode. **This project would not exist without that work.**

MagicDex adds a complete desktop shell on top of it:

- the desktop itself (wallpaper, icon grid, taskbar, app drawer)
- window management (title bars, dragging, edge resizing, maximise, edge snapping,
  close, minimise, true fullscreen)
- a touchpad input engine (one-finger move / click, two-finger scroll, right click,
  long-press window drag, jitter and lift-off suppression)
- external mouse (relative motion, buttons, wheel) and physical keyboard forwarding

### Tested on

Developed and tested on a **Galaxy Z Flip5 (US model, One UI 9)**.

Nothing in the approach depends on Flip5-specific hardware, so other Android devices that
support "virtual display + freeform windows" should work. **The input feel thresholds were
tuned against the Flip5's touch panel** (see limitation 5 below), so other devices may need
recalibration.

### Features

- **Desktop shell**: wallpaper, app icon grid, taskbar, app drawer, clock.
- **Windows**: title-bar dragging, edge and corner resizing, maximise (□),
  true fullscreen (⛶), snap to left / right half by dragging to an edge, maximise by
  dragging to the top, close (✕), minimise (—).
- **Touchpad**: one finger moves the pointer / clicks, two fingers scroll, two-finger tap
  is a right click, long-press a title bar to drag a window, double-click it to
  maximise / restore.
- **External mouse**: relative motion, buttons, wheel; the UI switches to landscape when
  a mouse is connected.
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
- bottom buttons: keyboard / Win keyboard / desktop / speed / ✕ (stop the session).

![The cover screen while folded: a full-screen touchpad with keyboard / Win keyboard / desktop / speed / stop along the bottom](docs/images/cover-touchpad.png)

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

1. **True fullscreen (⛶) is a one-way door.** Once a task is in true fullscreen there is
   no way back to freeform on this ROM — `am task resize`, `am task resizeable`,
   `moveTaskToDesk` and `createDesk` are all no-ops or unimplemented. To get a window
   back you have to close the app and reopen it from the taskbar. For a reversible
   "fill the screen but stay a window", use □ maximise instead.
2. **Some apps disable their own fullscreen button in windowed mode.** They do this as
   soon as they detect a multi-window environment (Bilibili's player fullscreen button,
   for example, does nothing in a freeform window). It only works in true fullscreen.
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

### Dependencies

- [libadb-android](https://github.com/MuntashirAkon/libadb-android) (ADB layer ported
  from [anyapk](https://github.com/sam1am/anyapk))
- [scrcpy](https://github.com/Genymobile/scrcpy) (control message format and injection
  logic modelled on its server)

### License

MIT — see [LICENSE](LICENSE). Upstream [sam1am/localdex](https://github.com/sam1am/localdex)
carries no license file; this project is a derivative published under the MagicDex name,
and the LICENSE keeps the upstream attribution.
