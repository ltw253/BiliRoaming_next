# BiliRoaming_next 1.7.5

适配哔哩哔哩 Android **9.8.0**（`tv.danmaku.bili`，versionCode `9080300`）。

> 本说明与上一个正式版 **1.7.4** 对比。

## 下载

| 文件 | 适用人群 | 说明 |
| --- | --- | --- |
| `BiliRoaming_1.7.5.apk` | root / LSPosed 用户 | Xposed 模块本体 |
| `bilibili_9.8.0_BiliRoaming_1.7.5_lspatch_noroot.apk` | 无 root 用户 | LSPatch 整合包（如提供） |

## 新增

- **WiFi / 流量分别设置清晰度**：视频全屏、半屏、直播清晰度可分别设置 WiFi 与移动网络下的值。
  - 设置 → 播放与画质中只保留 6 项：全屏/半屏/直播 × WiFi/流量
  - 按当前网络类型在播放/进入直播间时动态生效，切换网络无需重启客户端
  - 旧版本的清晰度设置会作为迁移兜底，不会突然掉画质
- **隐藏直播间水印**：设置 → 净化 → 隐藏直播间水印，可去除直播间左上角的「bilibili直播」与房间号水印（右上角片源自带标识无法去除）。

## 修复

- **长按播放速度不生效**：改为每次长按动态读取设置（改完无需重启客户端），并覆盖 B 站按视频实验计算长按倍速的入口，600% 等自定义倍率真正生效。
- **设置内搜索时分割线变宽**：过滤时同步隐藏被过滤行的分割线。

## 变更

- **二级菜单层次感**：打开二级菜单时主菜单自动变暗，并增加打开/关闭过渡动画（缩放 + 淡入淡出）。
- **功能标签更新**：长按复制、大会员板块、故事视频广告、自定义动态、弹窗模糊背景等已稳定的功能移除「实验」标签。
- **直播清晰度描述更新**：清晰度实际按设置生效，客户端界面可能显示为「自动」。
- **清晰度选项精简**：移除旧的默认清晰度设置项，只保留 WiFi / 流量两套。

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
- 免 root 版与官方版签名不同，安装前请先卸载官方哔哩哔哩或旧版整合包。

## 致谢

- [yujincheng08/BiliRoaming](https://github.com/yujincheng08/BiliRoaming)
- [JingMatrix/LSPatch](https://github.com/JingMatrix/LSPatch)

## 免责声明

本项目仅供学习与技术研究使用，请勿用于商业用途，请勿在哔哩哔哩站内或任何公开场合宣传本项目。使用风险由使用者自行承担。
