# BiliRoaming_next 1.7.5-fix

适配哔哩哔哩 Android **9.8.0**（`tv.danmaku.bili`，versionCode `9080300`）。

> 1.7.5 因存在较多问题已撤回，本版本为修复版，并合并了社区 PR。
> 与上一个可用的正式版 **1.7.4** 对比。

## 下载

| 文件 | 适用人群 | 说明 |
| --- | --- | --- |
| `BiliRoaming_1.7.5-fix.apk` | root / LSPosed 用户 | Xposed 模块本体 |
| `bilibili_9.8.0_BiliRoaming_1.7.5-fix_lspatch_noroot.apk` | 无 root 用户 | LSPatch 整合包（如提供） |

## 修复

- **设置开关不落盘**：开关点击只改视觉状态、未写回偏好，导致重启客户端后设置恢复默认（LSPatch 整合包下尤其明显）。
- **UPOS 服务器测速失效**。
- **封面比例调节失效**。
- **自动点赞失效**、**净化分享失效**。
- **禁用播放器长按加速失效**。

## 新增

- **WiFi / 流量分别设置清晰度**：视频全屏、半屏、直播清晰度可分别设置 WiFi 与移动网络下的值。
- **隐藏直播间水印**：去除直播间左上角「bilibili直播」与房间号水印。
- **净化直播间浮窗**：增加更多可选项。

## 变更

- 移除已失效的「修复 UP 主空间」功能。
- 移除空降助手停止服务后失效的 SponsorBlock 相关配置与代码。
- 移除旧版直播间样式相关功能。
- 移除 x86 / armeabi-v7a 支持（保留 arm64-v8a，减小安装包体积）。
- 设置页布局微调；大会员模块优化暂未合入，保持原有逻辑。

## 已知问题

- 长按倍速超过 300% 时仍受 IJK 播放器原生上限（3x）限制，尚未合入原生层方案。

## 注意

- 1.7.3 起使用新签名证书，从 1.7.2 及更早版本升级请**先卸载旧模块**。
- 免 root 版与官方版签名不同，安装前请先卸载官方哔哩哔哩或旧版整合包。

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

## 致谢

- [yujincheng08/BiliRoaming](https://github.com/yujincheng08/BiliRoaming)
- [JingMatrix/LSPatch](https://github.com/JingMatrix/LSPatch)
- [shijianmiao](https://github.com/shijianmiao)（社区 PR）

## 免责声明

本项目仅供学习与技术研究使用，请勿用于商业用途，请勿在哔哩哔哩站内或任何公开场合宣传本项目。使用风险由使用者自行承担。
