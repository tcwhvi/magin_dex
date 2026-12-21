# desktop-chrome-ime — 窗口收起响应 & 手机屏省电调暗

状态：ready_for_impl（2026-12-21，用户确认：不改输入法，候选留手机屏 + 自动变暗，同时修标题栏延迟）

## 目标

1. 窗口最小化 / 关闭后，桌面壳自绘标题栏（以及关闭后的任务栏图标）立即消失，不再等 DexShell 轮询。
2. 虚拟屏上的输入框（添加小组件搜索框）拉起系统输入法、候选词显示在手机屏时：屏幕照常点亮
   （不能屏蔽，否则看不到候选词），但空闲 5 秒后自动调暗；打字期间按键活动会续亮/续时，
   暗了再按键会重新点亮。普通在虚拟屏 App 里打字（候选不在手机屏）不点亮手机屏。

## 口径

1. **标题栏立即消失**：`DesktopController.appWindows()` 过滤 `hiddenTasks`（最小化）与
   `closingTasks`（点 ✕ 后等待 `am stop-app` 生效，4 秒过期兜底）；`taskbarTasks()` 同时过滤
   `closingTasks`。关闭时清掉该任务的 `optimistic` / `restoreBounds`。
2. **自动调暗**：`setDimmed(false)` 一律 `armDimTimer()`；`setDimmed(true)` 的
   `imeStillVisible()` 防熄屏只对 `ViewerActivity` 自己的屏幕键盘（`keyboardVisible`）生效，
   虚拟屏其它输入框的系统输入法不再阻止调暗。
3. **键盘活动**：`MouseReader` 只读旁听实体键盘 evdev（不 grab；键鼠一体节点复用现有读循环），
   普通键（code < 0x100）按下发 `K` 行；`ScrcpySession` 主线程转给 `ViewerActivity`。
   `ViewerActivity` 仅在 `systemImeShown && !keyboardVisible` 时把按键当成屏幕活动：
   暗则点亮、亮则重置 5 秒计时。

## 验收

- 窗口最小化/关闭 200ms 内标题栏消失；最小化保留任务栏图标可恢复，关闭后任务栏图标立即消失。
- 搜索框拉起输入法：手机屏点亮；持续打字保持亮；停手 5 秒后自动变暗（搜索框/IME 仍开着也变暗）；
  变暗后再按键重新点亮；GT Remote 等无手机屏候选词的打字不点亮手机屏；触摸点亮/5 秒暗行为不变。
