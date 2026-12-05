# BiliRoaming_next 1.7.4

适配哔哩哔哩 Android **9.8.0**（`tv.danmaku.bili`，versionCode `9080300`）。

> 本说明与上一个正式版 **1.7.3** 对比。

## 下载

| 文件 | 适用人群 | 说明 |
| --- | --- | --- |
| `BiliRoaming_1.7.4.apk` | root / LSPosed 用户 | Xposed 模块本体 |
| `bilibili_9.8.0_BiliRoaming_1.7.4_lspatch487_noroot.apk` | 无 root 用户 | LSPatch 整合包（如提供） |

## 新增

- **主题色系统**
  - `设置 → 主题颜色`：默认配色 / 从图片取色 / 自定义颜色
  - **HSV 调色板**：色相条 + 饱和度/明度面板 + 十六进制输入，可自由选择任意颜色
  - 从图片取色：选择任意图片自动提取主色
  - 主题色通过广播同步到模块 App，两边界面配色一致
- **Material 3 组件化**
  - Roboto + M3 type scale、24dp 圆角分组卡片（行间 1dp 横线）、Material Symbols 24dp 图标
  - 自绘 M3 Switch（关闭：描边 + ✕ / 开启：主题色 + ✓）、M3 Slider（连续无刻度点、离散吸附到点）
  - Filled/Text Button、Chip、扩展 FAB、Outlined 搜索框、state layer/ripple 与容器入场动效

## 修复

- 修复启动哔哩哔哩后快速打开漫游设置时的闪退（资源注入时序 / 重复 addAssetPath）。
- 修复切换主题色、重启客户端后设置项前的图标消失。
- 修复设置页/二级弹窗在日间模式下变白的问题（改为日/夜双调色板，跟随宿主主题）。
- 设置页延迟刷新增加异常兜底，资源异常不再崩溃宿主。

## 变更

- 应用内「项目主页 / 帮助 / 更新 / 反馈」等链接指向本仓库。
- 作者列表移除「（适配新版）」后缀。
- 应用内更新检查适配本仓库 Release 的 `v` 前缀标签。

## 界面预览

<table>
<tr>
<td><img src="https://github.com/ltw253/BiliRoaming_next/blob/main/imgs/ui_1.7.4_settings.jpg?raw=true" width="230" /></td>
<td><img src="https://github.com/ltw253/BiliRoaming_next/blob/main/imgs/ui_1.7.4_palette.jpg?raw=true" width="230" /></td>
<td><img src="https://github.com/ltw253/BiliRoaming_next/blob/main/imgs/ui_1.7.4_module_dark.jpg?raw=true" width="230" /></td>
<td><img src="https://github.com/ltw253/BiliRoaming_next/blob/main/imgs/ui_1.7.4_module_light.jpg?raw=true" width="230" /></td>
</tr>
<tr>
<td align="center">设置页（暗色）</td>
<td align="center">HSV 调色板</td>
<td align="center">模块 App（暗色）</td>
<td align="center">模块 App（日间）</td>
</tr>
</table>

## 注意

- 1.7.3 起使用新签名证书，从 1.7.2 及更早版本升级请**先卸载旧模块**。
- 哔哩哔哩本体更新后首次启动仍有一次约 5 秒的映射扫描（固有成本）。
- 主题中的部分颜色（如自定义主题色）需要重启客户端或重新打开设置后完全生效。

## 致谢

- [yujincheng08/BiliRoaming](https://github.com/yujincheng08/BiliRoaming)
- [JingMatrix/LSPatch](https://github.com/JingMatrix/LSPatch)

## 免责声明

本项目仅供学习与技术研究使用，请勿用于商业用途，请勿在哔哩哔哩站内或任何公开场合宣传本项目。使用风险由使用者自行承担。