# MagicDex — Technical Breakdown

> **来源说明**：本文档来自上游项目 [sam1am/localdex](https://github.com/sam1am/localdex)，
> 描述的是它如何把 DeX 跑在设备内部——这部分机制 MagicDex 原样继承。
> 文中的产品名已统一改为 MagicDex；MagicDex 在此之上新增的桌面外壳、窗口管理与
> 触摸板输入引擎不在本文范围内，见 `contracts/touchpad-ux/SPEC.md`。
>
> **2026-12-15 更新（v0.0.51）**：MagicDex 已不再走「scrcpy-server 视频编解码」链路。
> 现在由 shell 助手 `tf.Helper`（`helper/tf/Helper.java`，app_process，shell 身份）直接
> 创建同一个公共虚拟显示器；App 通过 `SurfaceBridgeProvider`（ContentProviderExternal）
> 把外接屏 SurfaceView 的 Surface 交给它，系统合成结果直接落到外接屏上——没有 H.264
> 编码、码流和解码。输入仍使用下文描述的 scrcpy 控制消息格式（stdin 二进制协议），
> 注入由 helper 直接经 `InputManager` 完成。下文关于 scrcpy 服务端与视频管线的内容
> 为上游原始设计，保留作原理参考（ADB 层、虚拟显示器、freeform 强制等机制仍然适用）。

How MagicDex runs Samsung DeX on-device with no computer, no root, and no
floating overlay window.

## Architecture

```
MagicDex app ──(ADB over TLS, loopback)──▶ adbd
    │  1. push scrcpy-server v4.1 to /data/local/tmp
    │  2. app_process … com.genymobile.scrcpy.Server new_display=1920x1440/240
    │  3. wm set-display-windowing-mode -d <id> 5   (force freeform)
    │  4. open ADB streams to localabstract:scrcpy_<scid>
    ▼
scrcpy server ──▶ creates virtual display ──▶ One UI runs the desktop on it
    │  H.264 video ──▶ MediaCodec ──▶ SurfaceView (fullscreen viewer)
    ◀─ mouse / scroll / key control messages (scrcpy control protocol)
```

The app never shells out to an `adb` binary — it speaks the ADB protocol
directly to `adbd` on localhost.

## The ADB layer

Ported from [anyapk](https://github.com/sam1am/anyapk):

- [libadb-android](https://github.com/MuntashirAkon/libadb-android) implements
  the ADB wire protocol and TLS.
- Wireless-debugging **pairing** discovers the pairing port via mDNS
  (`_adb-tls-pairing._tcp`) and takes the 6-digit code through a notification
  inline reply (you can't leave the Settings screen during pairing — the code
  regenerates).
- A custom **Conscrypt** build is required: the SPAKE2 pairing secret is
  derived from the TLS exporter, which stock TLS stacks don't expose to apps.
- After the first successful connection the app grants itself
  `WRITE_SECURE_SETTINGS` via `pm grant` (allowed for this permission because
  it's declared `development`), so it can re-enable wireless debugging after a
  reboot or network change without a trip to Settings.

## The display: virtual, with freeform forced

The session starts the bundled scrcpy server with `new_display=<WxH/DPI>`,
which creates a trusted virtual display owned by shell. Virtual displays have
two big advantages over the `overlay_display_devices` approach: **no preview
window on the main screen**, and **no global settings modified**.

But on Android 16 QPR2+ (the base of One UI 8.5/9), freeform windowing no
longer activates on app-created virtual displays
([scrcpy #6143](https://github.com/Genymobile/scrcpy/issues/6143)) — every app
launches fullscreen with no window controls. The fix comes from
`DisplayWindowSettings.getWindowingModeLocked()` in AOSP: the **per-display
persisted windowing mode is checked before every desktop-mode heuristic**
(`mIsPc`, `isPublicSecondaryDisplayWithDesktopModeForceEnabled()`, …), and
there is a shell command that sets it:

```sh
wm set-display-windowing-mode -d <displayId> 5   # 5 = WINDOWING_MODE_FREEFORM
```

MagicDex parses the display id from the server's `New display: … (id=N)` log
line and runs this automatically. Verified on One UI 9: the display comes up
`fullscreen` and flips to `freeform`, after which apps open as movable,
resizable windows with AOSP drag-handle decor.

### Why not an overlay display?

`settings put global overlay_display_devices "WxH/DPI"` also creates a
secondary display, and DeX treats it like an external monitor with its full
window management. Two dealbreakers, both verified in AOSP source and on
device:

1. **The preview window can't be hidden.** `OverlayDisplayWindow` draws a
   preview of the display on the main screen: position is clamped on-screen
   (`x = max(0, min(x, screenWidth - width))`), alpha (0.8) and scale (0.5)
   are hard-coded, there is no setting or property to hide or move it, and
   Samsung builds it non-touchable.
2. **Caption drags crash SystemUI.** On One UI 9, dragging a window by its
   caption on the overlay display kills the `wmshell.main` thread with an NPE
   (`DesktopModeVisualIndicator` → `DesktopStateImpl` constructed with a null
   display context) — with both touchscreen and mouse-style injection. The
   freeform-forced virtual display does not trigger this path.

## The scrcpy client

The server binary is the official
[scrcpy release](https://github.com/Genymobile/scrcpy/releases) v4.1, bundled
as `app/src/main/assets/scrcpy-server` and pushed to
`/data/local/tmp/magicdex-scrcpy-server.jar` each session. The client half of
the protocol is implemented in `app/src/main/java/com/magicdex/scrcpy/`:

- **Server start** (over an ADB `shell:` stream):
  `CLASSPATH=… app_process / com.genymobile.scrcpy.Server 4.1 scid=<8hex>
  log_level=info video=true audio=false control=true video_codec=h264
  tunnel_forward=true send_device_meta=false send_dummy_byte=false
  new_display=<spec>`. The version argument must exactly match the bundled
  server. With `tunnel_forward=true` the server listens on the abstract socket
  `scrcpy_<scid>`; the app opens two ADB streams to
  `localabstract:scrcpy_<scid>` (video, then control) — the same mechanism
  `adb forward` uses.
- **Video stream framing** (v4.1): a 4-byte codec id (`"h264"`), then packets
  with 12-byte headers. If the first byte's MSB is set it's a *session packet*
  (4B flags, 4B width, 4B height — sent at capture start/rotation); otherwise
  8B pts+flags (bit 62 = codec config, bit 61 = key frame) followed by a 4B
  payload size. Config packets (SPS/PPS) are queued to a `MediaCodec` H.264
  decoder with `BUFFER_FLAG_CODEC_CONFIG`; frames render straight to the
  viewer's `SurfaceView`.
- **Control messages**: `INJECT_TOUCH_EVENT` (32 bytes), `INJECT_KEYCODE`
  (14 bytes), `INJECT_SCROLL_EVENT` (21 bytes; scroll values are i16
  fixed-point over the range [-16, 16]). Device messages arriving on the
  control socket (clipboard etc.) are drained and discarded.

## Input model: virtual mouse

The viewer does not forward touches as finger events — it emulates scrcpy's
"sdk mouse" (`pointerId = -1`, a hover move before each press, and
`actionButton`/`buttons` state):

- one finger = mouse click / drag (window handles, sliders, selection)
- two fingers = scroll wheel (a mouse-drag in a list selects instead of
  scrolling, so scrolling gets its own gesture)
- Back (key or gesture) = `KEYCODE_BACK` injected to the DeX display

A desktop is mouse-oriented anyway, and this matches how desktop scrcpy —
the reference client for this display — behaves.

## adb equivalents

Every step maps to a plain adb command, useful for debugging from a computer:

```sh
adb pair 127.0.0.1:<port> <code>                  # pairing (app: SPAKE2 via libadb)
adb connect 127.0.0.1:<port>                      # connect (app: mDNS + TLS)
adb push scrcpy-server /data/local/tmp/…          # app: head -c trick over exec:
adb shell CLASSPATH=… app_process / com.genymobile.scrcpy.Server 4.1 …
adb shell wm set-display-windowing-mode -d <N> 5  # the freeform fix
adb forward tcp:27183 localabstract:scrcpy_<scid> # app: direct ADB streams
scrcpy --display-id=<N>                           # view the same desktop from a PC
```

## Desktop shell: our own DeX chrome

The system gives a virtual display nothing but a tiny freeform drag handle — no
title bar, no taskbar, no snap. One UI 9 ships AOSP's desktop windowing
(`DesktopModeWindowDecorViewModel`, `DesktopTasksController`, `wm shell
desktopmode …`), but the feature is gated on `DesktopModeStatus`, and the WMShell
checks log `shouldCreateOrWarmUpDesk skipping displayId=N reason: desktop
ineligible` / `desktop not supported` on this phone: `config_supportDesktopMode`
is off and the DeX packages (`desktoplauncher`, `com.samsung.android.app.dex`)
are not on the firmware. Flipping `force_desktop_mode_on_external_displays` only
changes `DesktopDisplayModeController`'s `isDesktopFirst` flag — decoration
stays off.

So MagicDex draws the desktop itself, in the viewer, on top of the video
(`com.magicdex.desktop`):

```
DexShell ──(dumpsys activity activities | grep …)──▶ task list, z-order, bounds
    │                                                  (polled ~2×/s, 450 ms)
    │──am task resize <id> l t r b ──▶ move / resize / snap / maximise
    │──wm shell desktopmode moveTaskToFront <id> ──▶ raise a window
    │──am stop-app <pkg> ──▶ DeX-style close
    │──am start --display <n> --windowingMode 5 ──▶ launch an app as a window
    ▼
DesktopController ──▶ painted over the video (phone screen or presentation)
    • per-window title bar: icon, label, — / □ / ⛶ / ✕, drawn on the strip where
      the system drag handle sits, so it hides that handle
    • taskbar: app drawer button, icons of every app task, active underline, clock
    • fullscreen mode: chrome hides, edges reveal it on hover (see below)
    • app drawer panel, snap preview, pointer
```

Why the task list can be parsed cheaply: `dumpsys activity activities` prints
`Display #<id>` per display, then tasks top→bottom (`#taskId type=… visible=…
mode=freeform`), `mBounds=Rect(l, t - r, b)`, `isMinimized=…`, and a
`* Hist #0: ActivityRecord{… pkg/activity t<taskId>}` line that names the app.
Filtering those five line shapes with `grep -E` keeps the dump at ~2 KB instead
of ~120 KB. A task with no `mBounds` is filling the display; that is reported as
the full display rect.

Input model follows the same "the phone is a trackpad" rule as the rest of the
viewer: presses are resolved at the **pointer** position, not at the finger.
A touchpad press is not a mouse button, though — it only *arms* chrome:

- swipe over a title bar → the pointer moves, nothing is grabbed. A drag starts
  only from a deliberate grab: long-press (420 ms, haptic tick) then move, or
  double-tap and keep the second press down
- same rule on window edges (9 px) for resizing
- tap a title bar → raise; double-tap → maximise/restore; buttons: — minimise
  (show desktop), □ maximise/restore, ⛶ fullscreen, ✕ close (long-press the
  taskbar icon closes too)
- drag to a screen edge → snap left/right, to the top → maximise
- physical mice keep press-drag, because their button is real

Fullscreen is a **bounds state**: the task is resized to the whole display
(0,0 - full) and the chrome hides; restore resizes back to the remembered rect.
Windowing-mode switching (`am start --windowingMode 1` on the running task) was
tried first and rejected: One UI 9 applies it unreliably for existing tasks
(usually `TaskLaunchParamsModifier … inherit-freeform` drops it; Chrome even
spawns a second task), while `am task resize` is deterministic — and with no
system decorations on the display a full-bleed freeform window looks identical
to true fullscreen.

Fullscreen interactions (return to window / desktop / other apps):

- pointer into the top 10 px → the full-width title bar slides in (⛶ shows the
  contract glyph); it hides again ~1.4 s after the pointer leaves
- pointer into the bottom 10 px → the taskbar slides in (switch apps, back to
  desktop via the clock or the focused app's icon, ☰ drawer)
- Esc (hardware or on-screen keyboard) → leave fullscreen; □ → leave at
  maximised size; ⛶ → leave at the remembered window size
- long-press-drag the revealed bar → the window is restored and follows the
  pointer; double-tap the bar → restore
- the fullscreen state is derived from live bounds (fills the display), so it
  survives lost process state

When the desktop shell consumes a press the pointer still follows the finger
(`suppressClick = true` in `Controller.forwardTouchpadEvent`), so a window drag
behaves exactly like a mouse drag, and the release is not injected as a click.

Window defaults: a task that appears with a small box or as full screen is
re-sized once to 66 % × 72 % of the display (cascaded), so apps open at a
desktop size instead of the freeform default.

## Known quirks (desktop shell)

- **Minimise = show desktop.** There is no per-task minimise command in the
  shell; the button raises the desktop above every window instead. Windows stay
  in the taskbar and come back with one click.
- **Close is `am stop-app`** (the process is really stopped, like finishing the
  task) — an app that is closed this way restarts fresh.
- The title bar is paint, not a window: it lives in the viewer overlay, so it
  exists only while MagicDex is showing the display. That is also why it can
  hide the system drag handle.
- A window that is still being polled can lag the pointer by one poll (~450 ms)
  when it has just moved; the shell keeps a 1.5 s optimistic rect to cover it.
- Switching sessions is slow (~30 s on this device): the app re-connects ADB
  over wireless debugging before the display appears.


## Known quirks

- The window drag-handle menu's **split-screen** button targets the phone's
  built-in screen, not the DeX display (stock handle-menu behavior).
- The freeform decor is AOSP's drag-handle style, not the classic DeX title
  bar — DeX's own decor only appears on displays it fully manages (external /
  overlay), where the SystemUI drag crash lives.
- Windows launched *before* the freeform forcing lands stay fullscreen; the
  app applies the mode before the viewer becomes interactive, so in practice
  everything the user opens is freeform.
