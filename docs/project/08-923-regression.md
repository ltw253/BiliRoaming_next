# 9.23 修复与回归记录

本地开发版 1.7.7-dev-round14，基于 main 的 25fce225 工作树。未发布。手机为 Android 16、LSPosed、粉版 9.23.0（9230300）。下表涵盖多轮开发版，最终版重复检查了首页、设置、评论和备份解析。未在同一手机降级安装 9.8。

## 已有实测

| 范围 | 结果 | 边界 |
| --- | --- | --- |
| 首页 | 数字展开限制在个人统计区域。冷启动、下拉换批、滚动后播放和弹幕计数可见，带点赞标签的卡片正常。最终版三次返回分别过滤 1/10、2/9、1/10 | 标签由服务端下发。未开启外部 AI 复测 |
| 评论 | 原生菜单自由复制、长按直接复制、主评、楼中楼、选词、复制全部、取消和长评展开已测试。最终版长按能显示完整多行正文 | 未遍历所有富文本控件 |
| 视频及个人页 | 长按保存封面、我的服务上移、隐藏合集、屏蔽评论和相关推荐、关闭后恢复评论。视频页关注按钮已测 | 原生空间接入 Hilo 预取，仍需多种主页布局逐项对照 |
| 速度 | 手动选择 1.25 倍后换视频和临时长按松手保持 1.25 倍。已恢复原速 | round14 受 300% 限制。后续开发版已在部分 IJK 构建上解决，见[长按倍速实测](09-923-long-press-speed.md) |
| 直播 | 已观察到水印、系统提示、礼物及购物卡变化。进房原画 10000，手选 720P 可保留 | 250 也可能来自手选或其他请求。不能据请求值保证所有房间全程原画，部分角标仍显示 |
| 设置 | 冷暖启动进入设置，新旧 PCDN 开关同步 false → true → false。导入后重新打开设置读取已提交内容 | 未拿用户真实配置做覆盖测试 |
| 备份 | Android 上以合成偏好测试发布版编译出的 SettingsBackup。六种类型往返、保留本地凭据和 AI 开关、合并缺项、七种错误输入均通过 | 测试替换了偏好存储，未模拟设备空间耗尽 |
| 缓存导出 | SAF 选择目录并导出 262400 字节样本，SHA-256 相同 | 未验证大体积真实多分段缓存 |

## 使用和兼容说明

- 首页 AI 在本地过滤之后工作，默认在本地结果足够时保留至少六张卡片。严格模式可滤空。批次共享 2.5 秒期限，失败时保留本地结果。关闭开关后不再开始下一批请求。
- AI 翻译和推荐过滤共用显式填写的地址与模型。缺项时保留原内容。测试机两项已配置。备份不带接口地址、密钥、解析服务器、AI 联网开关和标题缓存。导入旧文件也保留本机这些值。
- 自动审批拒绝在开启外部 AI 过滤时加载个性化首页，本轮回归期间两项 AI 均关闭。测试结束已恢复原有推荐过滤开启、字幕翻译关闭，保持客户端停止。
- [Issue 18 分析](07-issue18.md) 记录了设置任务复用和 9080300 专用布局兼容路径。原版 9.8 APK 复查 11 个类和 11 个成员均存在。尚缺报告机型和 9.8 真机验证。
- 暂停广告、激励广告、UP 主推荐广告、荣誉、指令弹幕、蓝字搜索和评论引导仍缺稳定样本。直播遮罩、预约、顶部活动、竖屏弹窗、外层面板和送礼入口需逐项对照。真实 CC 翻译渲染、平板布局、动态关注按钮、图片和文本折叠也未完成全量视觉验证。
- 旧收藏按要求排除。下列 37 项仅保存设置，界面已标为未实现。不能据设置入口数判断可用功能数。

- `mini_follow_full`, `subtitle_translate_server`, `mini_subtitle`, `subtitle_import_save`
- `mini_danmaku`, `remember_lossless_setting`, `disable_auto_next_play`, `scale_to_switch_ratio`
- `remove_video_screenshot_watermark`, `prefer_lossless`, `release_audio_focus`, `trial_vip_quality`
- `time_airborne`, `force_old_comments`, `disable_auto_float`, `live_no_block`
- `block_recommend_guidance`, `block_top_activity`, `block_home_recent_used`, `dynamic_no_up_recall`
- `dynamic_force_old_tab`, `add_article_tab`, `ignore_blacklist`, `uid_copy_no_prefix`
- `block_tips`, `switch_dark_dialog`, `add_thai_animation`, `add_thai_movie`
- `grpc_proxies`, `delay_download_modules`, `auto_receive_coupon`, `enable_doc_provider`
- `disallow_collect_privacy_info`, `disable_non_official_alert`, `not_suicide`, `disable_comm_skin`
- `skin`

## 本地产物

两个文件均通过 apksigner verify 和 zipalign -c 4。免 Root 包保留宿主签名校验，已确认 sigBypassLevel 为 0。其内嵌宿主和模块与输入文件逐字节一致。最低 Android 9。宿主可能拒绝重签名，尚未实机安装验证。

| 文件 | SHA-256 |
| --- | --- |
| BiliRoaming_1.7.7-dev-round14.apk | 63451F17DF4491513425E32F20166EDF64C7CD149FAEF0B04F692A4DBF03AA56 |
| bilibili_9.8.0_BiliRoaming_1.7.7-dev-round14_lspatch_noroot.apk | C8A40C1C2C45EF8D4F2CA3C3634D4F5406076233D1CB7CF4B3459BC1287F9FB2 |
