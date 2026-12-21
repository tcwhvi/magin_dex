# mouse-capture — 外置鼠标指针捕获改造

状态：ready_for_impl（2026-12-14，用户确认「按这个方案来」）

## 目标

外置鼠标接入时，物理鼠标从「绝对坐标模拟指针」改为**指针捕获 + 相对位移**：
消除慢半拍、发飘、鼠标到屏幕边就停、系统指针与 MagicDex 光标双份不同步的问题；
鼠标速度独立可调。

## 不做

- 不改触摸板引擎（单指/双指手势、长按、拖动、防抖阈值）
- 不改键盘、桌面壳交互语义、scrcpy 控制协议（仍走 INJECT_TOUCH_EVENT）
- 不改视频链路（编码/解码/分辨率/码率）
- 不移除外置鼠标的横屏策略

## 口径

1. 检测到外置鼠标（USB/蓝牙、非虚拟、非内置触摸板）→ 对触摸板视图
   `requestPointerCapture()`；鼠标断开 → `releasePointerCapture()`。
2. 捕获成功后系统指针隐藏，鼠标事件以**相对位移**送达；指针可无限滑动，
   不再受手机屏幕边界限制。
3. 鼠标速度独立档位：0.5 / 0.75 / 1.0 / 1.5 / 2.0（默认 1.0，含义为
   1 屏幕像素鼠标位移 = 1 视频像素指针位移）；触摸板速度设置不受影响。
   有外置鼠标时，设置弹窗显示「鼠标速度」。
4. 鼠标移动事件到达即发送（不再等 8ms 固定节拍）；光标绘制同步更新。
5. 按钮/滚轮直通：按下立即注入 DOWN，按住移动注入 MOVE，松开注入 UP；
   滚轮沿用现有 sendScroll。
6. 桌面壳交互保留：鼠标在标题栏按下即拖（padMode=false）、窗口边缘按下即缩放、
   窗口按钮/任务栏点击生效；捕获路径与旧路径共用 DesktopController。
7. 捕获未生效或系统拒绝（无焦点等）→ 保持旧绝对坐标路径，功能不回退。
8. 窗口重新获得焦点（弹窗关闭、回前台）→ 自动重新申请捕获。
9. 鼠标断开 → 释放捕获并恢复竖屏（沿用现有 applyMouseOrientation 逻辑）。

## 2026-12-14 追加（用户口头需求）

10. **两个独立速度按钮**：「触板速度」始终显示，调触摸板速度；
    「鼠标速度」只在外置鼠标连接时显示（竖屏按钮栏放不下两个，且无鼠标时用不上）。
11. **屏幕调黑保留，但触摸必须点亮**：进入会话 5 秒后照旧把屏幕亮度调 0 省电；
    任何手指触摸（ACTION_DOWN）、鼠标移动/滚动、鼠标按键都立即 `setDimmed(false)`
    恢复亮度——黑屏不是真息屏，第一次触摸既要亮屏也要照常生效。
    屏幕保持常亮（`android:keepScreenOn` / `FLAG_KEEP_SCREEN_ON` 保留），
    避免系统息屏导致触摸板不可用。键盘打开/关闭的亮屏逻辑不变。
12. **物理键盘替代键（2026-12-14 追加；2026-12-15 用户要求废弃：F9/F10 映射不要了）**：
    Alt+Tab 与单独的 Win/Meta 键由 Android 输入策略层（PhoneWindowManager）在派发到应用
    之前消费。曾定补偿方案 F9=Alt+Tab、F10=Win 单击；**现行代码已不包含该映射，也不再
    恢复**。焦点屏在虚拟屏时按键直接进虚拟屏焦点窗口（Alt+Tab 自然进远程）；要做
    "有远程桌面时 Alt+Tab 给远程、否则切桌面窗口" 归入 launcher 桌面阶段。
13. **物理鼠标主键拖拽（2026-12-14 追加）**：scrcpy 官方 server 只对 HOVER_MOVE 或
    含次要按钮的事件使用 SOURCE_MOUSE；**主键 DOWN/MOVE/UP 会被降级为手指触摸**
    （`Controller.java` 的 `activeSecondaryButtons` 判断），导致远程桌面里左键拖选
    文字/拖拽变成触摸拖动。MagicDex 自定义 server：物理鼠标事件统一使用
    **pointerId = -2**，server 对 -2 强制 SOURCE_MOUSE（主键完整 DOWN/MOVE/UP，
    API 23+ 自动补 BUTTON_PRESS/RELEASE 序列）；触摸板仍用 -1，触摸语义不变。
    资产 `app/src/main/assets/scrcpy-server` 由 `scrcpy-src` 构建
    （**scrcpy 5.0.1 源码** + 本补丁）。
14. **不强制横屏（2026-12-14 追加）**：早期「插鼠标即强制横屏」是为了让系统指针的
    绝对坐标与视频坐标一一对应；指针捕获后事件是相对位移，方向与屏幕无关，因此删除
    强制横屏。强制横屏会引发 activity 重建，而输入设备列表在启动和按键状态变化时
    频繁回调，界面会在横竖屏之间反复跳动 —— 现在固定竖屏（manifest），运行时不再
    修改方向。「鼠标速度」按钮常显（标签缩为「鼠标」）。
15. **server 版本必须与客户端一致**：`ScrcpySession.SERVER_VERSION = 5.0.1`，内置
    server 必须由 5.0.1 源码构建，否则启动报
    `The server version (x) does not match the client (5.0.1)`。
16. **放松开必须把该键从 buttons 扣掉（2026-12-14 追加，卡死根因）**：
    `MotionEvent.getButtonState()` 在 `ACTION_BUTTON_RELEASE` 时仍包含被松开的键。
    server 只在「剩余 buttons == 0」时才补 `ACTION_UP` 并 `pointer.setUp(true)`，
    否则该指针一直留在 `PointersState` 里处于按下状态，后续 hover 事件被吞掉 ——
    表现为点击/拖选后鼠标“不能动”，过一会儿才恢复。客户端发送 UP 时用
    `buttons and button.inv()`；`ACTION_CANCEL` 与窗口失焦也要补发释放。
17. ~~**指针捕获无条件启用**~~ **（0.0.13 撤销）**：实机结论——手机屏幕显示系统指针
    （未捕获）时鼠标跟手、可拖选；一旦捕获生效（指针被隐藏）鼠标即失效，且调速度后
    必现。该 ROM 的 pointer capture 不可用，因此**整条捕获链路删除**（request/release、
    OnCapturedPointerListener、重捕与自愈、Controller.captured* 全部移除），鼠标只走
    绝对坐标路径：`dispatchGenericMotionEvent` 累积位移 + `dispatchTouchEvent` 转发按键，
    `mouseAccumulate` 的增益乘以用户「鼠标速度」。
18. **速度面板不能是 Dialog（2026-12-14 追加）**：AlertDialog 是独立窗口，弹出即抢
    焦点、可能连带影响输入分发；改为 `root` 内部的 scrim + 卡片浮层，不改变焦点。
    （捕获已删除，此条保留为交互约束：速度选择不得弹独立窗口。）

## 2026-12-21 追加（raw evdev 鼠标补回桌面壳交互）

19. **raw 鼠标左键必须先经桌面壳仲裁（2026-12-21，bug 修复）**：当前外置鼠标走
    shell 侧 `MouseReader`（EVIOCGRAB）→ `Controller.rawMouseReport` 的 raw 路径。
    该路径此前收到左键按下/松开直接 `buttonRelative()` 注入虚拟屏，绕过了
    `DesktopController`，导致自绘标题栏的 ✕ / — / □ / ⛶、拖窗、窗口外沿缩放、
    任务栏/抽屉点击全部无效（点击穿透到虚拟屏里的 App）。
    口径：
    - 左键按下先调 `DesktopController.press(x, y, padMode = false)`；返回非 `NONE`
      表示桌面壳消费，此次按下不向 App 注入 DOWN，移动走 `drag()`，松开走 `release()`；
    - 桌面壳未消费的按下/移动/松开，以及右/中/侧键，照旧经 `buttonRelative()` 注入 App，
      行为与修复前一致；
    - raw 报告的处理（含桌面壳回调）统一在主线程执行，与触摸板/绝对坐标鼠标路径一致；
    - 鼠标 reader 断流 / 会话停止时取消未完成的桌面壳手势并释放已注入的按键，避免卡住。

## 验收

见 examples.yaml，逐条在实机（Flip5 + 眼镜 Presentation）验证。
