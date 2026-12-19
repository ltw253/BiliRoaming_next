# PR #14 审查记录（2026-12-16）

PR：`ltw253/BiliRoaming_next#14` —「一大堆修复与优化」
作者：shijianmiao；base `main` (7951ce1d)；head `fix-copy` (8a9fa459)；状态 open / mergeable clean。
规模：36 个文件，+3410 / -4620，19 个 commit。
本评审基线：`support/9.23` @ `833d091f`（设置分类整理 + 已知问题修复后）。

## 合并模拟

把 PR patch 应用到 `main` 快照后，与 `support/9.23` 做 `git merge --no-commit`：

- **文本冲突只有 2 个文件**：
  - `hook/LiveRoomHook.kt`
  - `res/xml/prefs_setting.xml`
- 其余 34 个文件可自动合并（含 `XposedInit.kt`、`BiliBiliPackage.kt`、`PegasusHook.kt`、`ProtoBufHook.kt`、`MaterialSettings*`、`strings.xml`、`arrays.xml`）。
- **但自动合并干净 ≠ 语义兼容**。PR 基于 main（9.8/9.22 行为，注释中多处写「9.8.0 快照」），与本分支的 9.23 适配、设置分类整理和已验证功能存在明显语义冲突（见下）。

## 冲突与风险清单

### 1. 直播水印（高）——直接冲突
- PR 删除 `hide_live_watermark` / `no_live_mask` 两个设置和 `LiveRoomHook` 中的水印代码；把水印并入 `purify_live_popups` 多选（`liveWatermark`），由 `JsonHook` 按 9.8 的 `water_mark` 视图 id 隐藏。
- 9.23 水印是 Compose `WatermarkServiceImpl` / `WatermarkStore`，没有 `water_mark` 视图；我们的 9.23 方案已实机验证。
- 合并后若采用 PR 版本，**9.23 直播水印会回归**。
- 建议：保留本分支 `LiveRoomHook` 的 9.23 水印 hook；同时兼容新选项 `purify_live_popups` 的 `liveWatermark`（命中时也启用 9.23 hook），或保留 `hide_live_watermark` 开关并映射到 `liveWatermark`。

### 2. 视频页净化（高）——控制面重复、9.23 数据层 hook 被绕过
- PR 将 16 个视频页开关合并为二级多选 `purify_video_page`（`VideoPurifySpec`），并新增 3 个视图层净化：`purify_video_charge` / `purify_video_bgm_bar` / `purify_video_mention`（`VideoPagePurifyHook`，明确按 9.8.0 详情页结构编写：`charge_container`、`root_layout`、无 id ComposeView 等）。
- 本分支已验证的 9.23 实现是数据层：`remove_elec_button`（充电按钮）、`remove_video_popups`（推荐广告/商品/预约 + 每周必看横幅）、`block_activity_tab`（视频提及）等，另有 `WeeklyCollectionHideHook`。
- 冲突点：
  - 充电按钮：PR `purify_video_charge`（视图层，9.8 结构） vs 我们 `remove_elec_button`（数据层，已实机验证）；
  - 视频提及：PR `purify_video_mention`（视图层） vs 我们 `VIDEO_MENTIONS` 清理；
  - 每周必看横幅：PR 完全没有对应项，合并 PR 的 prefs（移除 `remove_video_popups` UI）会导致该已验证功能无开关；
  - PR 移除旧开关（`remove_pause_ad`、`skip_reward_ad`、`block_up_rcmd_ads`、`block_view_page_ads`、`block_upper_recommend_ad`、`remove_video_relate_*`、`remove_video_UgcSeason/honor/cmd_dms`、`block_word_search`、`block_comment_guide`、`block_video_comment`）的 UI，但 hook 仍读取这些 key；当前 `prefs_setting.xml` 仍是独立开关，两套控制面会不一致。
- 建议：
  - 采用 PR 的 `purify_video_page` 多选框架，但把本分支的 9.23 数据层 hook 作为实际执行层；
  - 在 `VideoPurifySpec` 中加入 `remove_video_popups`（或把每周必看并入 `purify_video_mention` 逻辑），并把 `remove_elec_button` 与 `purify_video_charge` 合并为一个 key（建议保留已验证的 `remove_elec_button`，或让 9.23 ProtoBufHook 同时读 `purify_video_charge`）；
  - 视频详情页分类里的独立开关改为一个「视频页净化」入口 + 少量 9.23 专属开关。

### 3. 评论区复制 / 评论图片（中）
- PR 删除 `CopyCommentHook`、`CommentImageHook`，重写 `CopyHook`（+790/-1546）：长按评论由直接自由复制改为弹窗菜单里的「自由复制」按钮；删除 `comment_copy`、`save_comment_image` 设置；新增 `utils/CopyDialog.kt`。
- 本分支 `CopyHook` 未改动（与 main 相同），因此自动合并会直接采用 PR 重写版；但我们重排后的设置仍暴露 `comment_copy`、`comment_copy_enhance`、`copy_comment`、`save_comment_image`，与 PR 不一致。
- 风险：PR 的 CopyHook 明确围绕 9.8/9.22 的 comment3/动态菜单类名编写，9.23 需实测；它不涉及本分支的 K 路径评论过滤/性别/大专属，这些 hook 不受影响。
- 建议：合并时移除 `comment_copy`、`save_comment_image` 入口与对应字符串；保留 `copy_comment`、`comment_copy_enhance`；在 9.23 上实测长按评论「自由复制」。

### 4. 被 PR 删除/合并的旧功能（中）
- 删除 hook/设置：`drawer`、`drawer_style_switch`、`disable_main_page_story`、`remove_up_vip_label`（PR 删除代码与设置；`DrawerHook`、`CoverHook`、`CommentImageHook`、`CopyCommentHook`、`PublishToFollowingHook` 整文件删除）。
- 我们 15 分类里仍保留：`drawer`、`drawer_style_switch`、`disable_main_page_story`、`remove_up_vip_label`、`comment_copy`、`save_comment_image` 等；合并时必须一起清理，否则出现死开关/缺失字符串。
- `DrawerHook` 删除后，PR 保留 `customize_drawer`、`drawer_style`（改为独立开关）；`CoverHook` 删除但 `pegasus_cover_ratio` 仍在（封面比例逻辑在 PegasusHook 中）；需回归封面比例与侧栏/我的页开关。
- PR 还从 prefs/strings 删除 22 个旧 key 的 UI（见下表），而本分支 15 分类仍逐项展示。

### 5. 设置结构/字符串/默认值（中）
- PR 基于旧分类；本分支已重排为 15 类。`prefs_setting.xml` 冲突不能简单取一边，需要把 PR 的 3 个新增项与 22 个移除项映射到新分类：
  - 新增：`purify_video_page`（视频详情页）、`long_press_save_cover`（播放器增强/首页与动态）、`vip_section_pull_up`（界面美化，依赖 `remove_vip_section`）；
  - 删除/合并：22 个旧 key（见 PR diff / `pr14_key_diff.txt`）。
- PR 同时删除部分字符串（`hide_live_watermark_*`、`no_live_mask_*`、`drawer_*`、`comment_copy_*`、`save_comment_image_*`、`remove_up_vip_label_*`、`disable_main_page_story_*` 等），本分支设置 XML 仍有引用；合并后需同步删除或保留字符串。
- PR 修正了历史默认值不一致：`VideoPurifySpec` 中 `block_view_page_ads` / `block_upper_recommend_ad` / `remove_pause_ad` 默认 `true`，旧 XML 无 defaultValue 显示为关；合并后应按 PR 的默认值统一 UI 与 hook。
- PR 给 `MaterialSettingsDialog` 图标映射加了 `long_press_save_cover`；本分支 122 个新 key 的图标走 `SettingIcons`，需给 `purify_video_page`、`long_press_save_cover`、`vip_section_pull_up` 补图标或确认 fallback。

### 6. 自动合并但需回归/加固的交互（中）
- `PegasusHook`：PR 增加 `shouldSkipDuplicateConvert`（同一响应被 convert 桥接与真实解析各回调一次时去重，修复「漫游屏蔽」重复注入）。与本分支 AI 视频过滤（`hookPegasusFeedConvert` 内 `AiVideoFilter.keepTitles`）**方向一致、可共存**：去重可避免同一次 feed 被 AI 过滤两遍/重复请求；合并后需确认 AI 过滤仍只执行一次且 `Pegasus: AI 过滤 X/Y` 正常。
- `XposedInit`：自动合并结果同时包含本分支新 hook（`WeeklyCollectionHideHook`、`UnlockGifHook`、`ShowSexHook`、`PicNoFoldHook`、`BlockFollowButtonHook`）和 PR 新 hook（`LongPressSaveCoverHook`、`VideoPagePurifyHook`、`WebViewHook` 常驻）；未发现重复注册（`:web` 分支的 `WebViewHook` 是独立进程，正常）。
- `ProtoBufHook`：PR 删除 `disable_main_page_story`、`remove_up_vip_label` 两段代码；本分支 9.23 K 路径评论/视频过滤与新增逻辑自动合并后需编译+回归。
- `BiliBiliPackage`：PR 删除 292 行旧映射（drawer/comment copy 等）；已检查本分支其他代码未引用被删成员（`descCopy`、`comment3Copy`、`drawerLayoutClass` 等仅 PR 重写的 `CopyHook` 内部使用新映射）；合并后需编译确认 9.23 新增映射未被破坏。
- 新功能兼容性：`LongPressSaveCoverHook`（+1105 行）深度 hook 9.8/9.22 的 `Ns0.v/Ns0.y`、`HiloWebView` 等混淆类；`VideoPagePurifyHook` 基于 9.8.0 快照；`WebViewHook`/`VipSectionHook` 改动也偏旧版视图。**这些是 PR 的主要价值，但都必须在 9.23 上逐项实测**，不能假设可用。
- PR 的 `AdBlockHook`（跳过 `AdPanelHelper.showPanel` + 隐藏暂停广告倒计时 ComposeView）按 9.8 结构；与本分支的 `remove_pause_ad` 可能重复但方向一致，需 9.23 实测。

## 结论与建议

1. **不建议把 PR #14 整体直接合并进 `support/9.23`**；2 个文本冲突易解，但会丢掉/绕过 9.23 已验证的直播水印、视频页净化与每周必看功能，并让设置出现两套控制面/死开关。
2. 推荐**分块移植**：
   - 先摘 **Pegasus 去重修复**（低风险、与 AI 过滤互补）；
   - 再移植 **视频页净化二级菜单 + VideoPurifySpec**，同时把 9.23 数据层 hook（充电/视频提及/广告/每周必看）接入 spec；
   - 直播保留 9.23 水印 hook，并接入 `purify_live_popups` 的 `liveWatermark`/`liveMask` 选项；
   - CopyHook 重写、长按保存封面、WebView 空间净化、VipSection 上提、暂停广告倒计时等按 9.23 实机逐项验证后再决定是否保留；
   - 设置/字符串按本分支 15 分类手工合并，清理 22 个旧 key 中不再使用的项。
3. 合并前必须做：编译 + 9.23 实机回归（启动、首页、视频详情、评论、直播、设置、复制、导出/备份）+ 9.8 兼容回归（如有设备）。

## 附：PR 相对 main 的设置 key 变化

- 新增：`long_press_save_cover`、`purify_video_page`、`vip_section_pull_up`
- 从 UI 移除（22）：`block_comment_guide`、`block_up_rcmd_ads`、`block_upper_recommend_ad`、`block_video_comment`、`block_view_page_ads`、`block_word_search`、`comment_copy`、`disable_main_page_story`、`drawer`、`drawer_style_switch`、`hide_live_watermark`、`no_live_mask`、`remove_pause_ad`、`remove_up_vip_label`、`remove_video_UgcSeason`、`remove_video_cmd_dms`、`remove_video_honor`、`remove_video_relate_nothing`、`remove_video_relate_only_av`、`remove_video_relate_promote`、`save_comment_image`、`skip_reward_ad`

## 9.23 实测适配记录（批次 1–3，2026-12-17）

- **VideoPagePurifyHook**：9.23 可用。实机日志 `VideoPurify: 充电=true 歌曲剧集栏=true 视频提及=true`、`已隐藏充电按钮`，充电按钮消失；9.23 的 `UnitedBizDetailsActivity` 不重写 `onResume`，原 `cls.hookAfterMethod("onResume")` 抛 `NoSuchMethodError`，已改为挂 `Activity.onResume` + 类名过滤。
- **JsonHook 直播净化**：9.23 可用；`liveWatermark` 已验证（通过本分支 Compose 水印 hook），其他 8 项待逐项验证。9.23 的 `LiveRoomActivityV3` 不重写 `onResume`，PR 的兜底 exact hook 抛 `NoSuchMethodError`，已改为只 hook 类自己声明的方法。
- **WebViewHook 空间净化**：9.23 用户空间是原生页面（`bilibili://space/2` 打开后无 WebView 请求，日志无 `purifySpace`），PR 的 `/x/v2/space` H5 响应改写不会触发；已保留代码供旧版使用，设置标注「实验」。9.23 空间净化需另找原生数据层入口。
- **LongPressSaveCoverHook**：PR 硬编码 `Ns0.y/Ns0.v/Ns0.q`、`com.bilibili.pegasus.feedbackdialog.model.ThreePointV5*` 等 9.8/9.22 混淆类；9.23 虽有 `ThreePointV5`/`NegativeFeedbackResponse`，但混淆类名与菜单流程不同，不能直接移植，需按 9.23 重新定位。
- **VipSectionHook**：9.23 dex 中找不到 `bili_layout_main_user_center`、`MineVipModuleManager`、`bili_layout_mine_vip_module_refactoring`，我的页面已非该视图结构，PR 的「整体上提」方案无法直接套用。
- **AdBlockHook**：9.23 dex 中找不到 `AdPanelHelper`，PR 的暂停广告面板/倒计时视图 hook 大概率不生效；本分支已有暂停广告处理逻辑保留。
- **CopyHook 重写**：9.23 仍有 `comment3`、`CommentItem$MenuItem`、`CommentSpanEllipsisTextView`，但 PR 硬编码 `vl.e`/`vl.h`/`holder.U`/`kntr.common.comment.page.ui.O0/x0`，需按 9.23 混淆类重定位后才能移植。
- **BiliBiliPackage / XposedInit**：因不整体 merge，本分支未引入 PR 对旧 hook 的删除；`WebViewHook` 已按 PR 改为常驻安装（主进程 + `:web`），启动无 `[E]`。

## 批次 4：9.23 评论复制实测（2026-12-17）

- 9.23 评论区长按后出现的是**原生评论操作菜单**（回复/分享/复制/硬核会员举报/加入黑名单），点击原生「复制」会正确复制整条评论（Toast「已复制该评论」，剪贴板为完整评论正文），说明基础复制在 9.23 原生可用。
- PR 的 CopyHook 重写硬编码 9.8/9.22 类：`vl.e`、`vl.h`、`com.bilibili.app.comment3.ui.holder.U`、`kntr.common.comment.page.ui.O0/x0`；9.23 dex 中均不存在，无法直接移植「复制」→「自由复制」菜单项替换。
- 本分支旧 CopyHook 在 9.23 长按评论时走 Compose/坐标兜底，按坐标命中到广告卡的 `938000播放` TextView，弹出错误的「自由复制内容：938000播放」。
- 已修复：`looksLikeChromeText()` 过滤播放量/点赞数/日期等元信息，不再把这类文本当正文；实机长按后不再弹错误内容，原生评论菜单照常可用。
- `comment_copy` / `comment_copy_enhance` / `copy_comment` 已标注「实验」，`comment_copy_enhance` 说明补充「9.23 评论区为 Compose，可能取不到正文；原生『复制』仍可用」。
- 待办：若要在 9.23 实现 PR 的「自由复制」菜单项，需先定位 9.23 评论 Compose 菜单的渲染与点击回调（PR 的 kntr/comment3 View 路径不适用）。

## 重要更正与后续方案（2026-12-19）

- 此前只解包了 39 个 dex 中的 12 个，导致「9.23 不存在目标类」的结论不完全准确。已重新解包全部 dex（`tools/new923_all_dex`）并复查：
  - `com.bilibili.app.comment3.ui.widget.menu.CommentMoreMenuDialog` 存在（classes6/25/18）
  - `MineVipModuleManager` 存在（classes31）
  - `AdPanelHelper` 存在（classes18）
  - `ThreePointV5Item`、`ThreePointV5` 存在（classes16/21/26/30 等）
  - `Ns0.*`、`vl.e/vl.h`、`holder.U`、`kntr...O0` 确实不在 9.23（这些是旧混淆名）
- **评论自由复制**：用户否决了剪贴板捕获方案（改变了原操作流程），已 revert（`be0734c7`），`copy_comment` 恢复「实验」。
- 9.23 原逻辑的正确挂点：
  - 菜单：`CommentMoreMenuDialog`（BottomSheetDialogFragment + RecyclerView）
  - 适配器：`defpackage.g1w`（`b: List<CommentItem.MenuItem>`、`c: Function1<CommentItem.MenuItem.Action, Unit>`）
  - 点击：`g1w.c` 回调 → `CommentMoreMenuDialog.M(action)` → 原生复制/关闭
  - 复制动作：`CommentItem.MenuItem.Action.COPY`
  - 方案：hook `g1w.onBindViewHolder` 后把 COPY 行文案「复制」→「自由复制」；hook 行点击/`g1w.c`，COPY 时不走原生复制而是取评论正文弹自由复制对话框，其它 Action 保持原逻辑。需从 `CommentMoreMenuDialog` 调用方捕获当前 `CommentItem` 正文。
- 我的服务上提、暂停广告、长按保存封面也需按完整 dex 重新评估（比之前判断更可行）。

### 进一步纠正（2026-12-19 晚）

- 实测发现 `CommentMoreMenuDialog` + `g1w` 是 **「更多」菜单**，不是长按评论弹出的菜单；长按菜单的祖先节点是 Compose View 链，不是 RecyclerView。
- 长按菜单对应 `x9q1.c`（`ShowLayer(menuItems, onItemClickFn)`）：`CommentContainerImpl$attachRepository$27$a.emit` 收到 `x9q1.c` 后调用 `commentContainerImpl.d().K3(cVar.a, cVar.b)` 显示 Compose 图层。
- 因此「原逻辑」实现需从 `K3(menuItems, onItemClickFn)` / Compose 菜单层的 `ynv` 回调入手，而不是 `g1w`。
- 临时写的 `CommentMenuFreeCopyHook`（基于 g1w）实测未生效，已删除，未进入任何提交/构建产物；设备已恢复 1.7.6。
- 结论：评论自由复制的原逻辑**尚未实现**，剪贴板方案已撤销；下一步沿 `x9q1.c` / `K3` / `ynv` 继续定位 Compose 菜单行渲染与点击回调。
