# launcher-widget-scaling — 桌面网格与小组件跨分辨率尺寸

状态：ready_for_impl（2026-12-21，用户确认按方案修复并装机实测）

## 目标

1080p / 4K 虚拟屏之间切换后，桌面 12×6 网格与 App 小组件保持相同占屏比例与内容尺寸：
不再出现「1080p 添加后切 4K 变小、4K 添加后切 1080p 变大」。

## 不做

- 不改窗口管理 / 桌面壳（DesktopController、DexShell）
- 不改小组件绑定、拖动排序、持久化格式（仍只存格数 `cw/ch`）

## 口径

1. **网格几何跟随实际窗口尺寸与密度**：`padX/padTop/padBottom/cellW/cellH` 由
   `updateMetrics(w, h, density)` 计算。LauncherActivity 启动时窗口仍是系统 freeform
   默认的 1920×1080（即使目标屏是 4K），随后才被 DexShell 拉满整屏，所以不能只在
   `onCreate` 算一次：
   - `onConfigurationChanged` 重算并 `render()`；
   - `DeskLayout.onSizeChanged` 兜底（窗口尺寸变了但没走配置回调时 post 重算并重排）；
   - 尺寸与密度都没变时不触发，避免循环重排。
2. **单位统一为 dp**：`AppWidgetProviderInfo.minWidth/minHeight` 和
   `OPTION_APPWIDGET_MIN/MAX_WIDTH/HEIGHT` 都是 dp；
   - 格数：`cw = ceil(minWidth / (cellW / density))`，高度同理；
   - 下发 options：`round((cw * cellW - gap) / density)`，高度同理（即实际容器尺寸的 dp 值）；
   - 之前代码拿 dp 的 minWidth 除以 px 的 cellW、又把 px 的 `cw * cellW` 当 dp 传给
     `updateAppWidgetOptions`，在 density≠1 时偏差 density 倍（221dpi ≈ 1.38×）。
3. 持久化的 `cw/ch` 仍为格数，跨分辨率保持同一格数 → 同一占屏比例。

## 验收

- 4K / 221dpi：`cell=300×300`；3×3 小组件容器约 888px、options 约 643dp
- 1080p / 160dpi：`cell=150×150`；同一 3×3 小组件容器约 444px、options 约 444dp
- 两个方向切换后小组件占屏比例一致、不缩成一小块也不溢出裁切
- 已有图标 / 小组件的显示位置与拖拽命中对新网格对齐
