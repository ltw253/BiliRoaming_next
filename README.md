# BiliRoaming_next

基于原版哔哩漫游，适配新版哔哩哔哩，并提供 LSPatch 版本给无 root 用户。

用户可于 [Releases](../../releases) 页面下载。

> 这是个人修改版，并非官方版本。使用前请阅读文末的说明与免责声明。

## 功能

- 解除番剧区域限制（需在设置中配置解析服务器）
- 广告过滤：首页 banner、视频页推广/推荐、暂停广告等
- 视频全屏/半屏清晰度设置
- **Material Design 3 设置界面**：分类清晰、支持搜索、胶囊状态标记
- **长按复制增强**：动态正文、动态评论、视频标题/简介
- 部分界面净化与功能增强
- 提供免 root 的 LSPatch 整合包

## 下载

前往 [Releases](../../releases) 页面：

| 文件 | 说明 |
| --- | --- |
| `*_noroot.apk` | LSPatch 整合版，**无需 root**，也无需安装 LSPatch 管理器 |
| `BiliRoaming_*.apk` | Xposed 模块，供 root / LSPosed 用户使用 |

支持的客户端：哔哩哔哩 Android **9.23.0**（`tv.danmaku.bili`，versionCode `9230300`），并保留 **9.8.0** 兼容路径（9.8 已完成基础模块回归，免 Root 包未实机回归）。

> 免 root 版与官方版签名不同，安装前请先卸载官方哔哩哔哩或旧版整合包，否则会提示签名冲突。

## 界面预览

![开发版设置首页、空降助手与模块主题色](imgs/settings_docs40.png)

以上为开发版实机截图，正式版功能以 [Releases](../../releases) 为准。

**我的提交** 位于「视频详情与评论 → 空降助手」，可查看本机在当前节点保存的记录。修改跳过时间仅对本机生效，不会改写社区数据。

## 性能实测

![v1.7.9 正式版与 docs40 开发版性能对照](imgs/perf_179_docs40.png)

<details>
<summary>测试方法与适用范围</summary>

- Redmi K20 Pro，Android 16，哔哩哔哩粉版 9.23.0，独立模块。两组使用同一份设置，均保留客户端数据。
- 每版冷启动 3 次。每轮首页往返滑动 4 次，再打开设置、搜索 `speed` 并关闭，共 3 次。打开和搜索各取 9 次操作的中位数，其余取 3 轮中位数。
- 冷启动用 Android 的 TotalTime；卡顿帧来自 gfxinfo。CPU 为操作窗口内应用主进程的用户态与内核态计时之和，不是响应时长。内存是主进程 PSS，视图数是采样时的存量。
- 为保留数据安装旧版，v1.7.9 基准包仅将安装版本号从 1579 调至 1580 并重新签名，已逐项核对其余文件与正式包一致。首页内容、网络、温度及内存回收均可能影响结果。

</details>

## 更新日志

见 [CHANGELOG.md](CHANGELOG.md) 和 [正式版发布说明](../../releases)。

## 使用说明

1. 安装后打开哔哩哔哩，进入「哔哩漫游设置」。
2. 打开主功能开关，并按需配置解析服务器。
3. 其余功能（广告过滤、清晰度等）可在设置中调整，部分选项需重启客户端生效。

## 反馈与问题

遇到 bug 或有功能建议，欢迎在本仓库的 Issues 中反馈。提交问题时请尽量附上：客户端版本、模块版本、复现步骤，以及日志（`Android/data/tv.danmaku.bili/cache/log.txt`）。

## 致谢

- [yujincheng08/BiliRoaming](https://github.com/yujincheng08/BiliRoaming)：原版项目
- [JingMatrix/LSPatch](https://github.com/JingMatrix/LSPatch)：免 root 方案
- 以及所有上游依赖与贡献者

## 许可证

本项目代码派生自 BiliRoaming，遵循 **GNU General Public License v3.0 (GPL-3.0)**，详见 [LICENSE](LICENSE)。

## 免责声明

本项目仅供学习与技术研究使用，请勿用于商业用途。请勿在哔哩哔哩站内或任何公开场合宣传本项目。使用本项目的风险由使用者自行承担。
