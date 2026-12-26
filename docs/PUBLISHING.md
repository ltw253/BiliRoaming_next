# 正式发布流程

1. 从已公开的 main 准备发布，确认待推送历史不含本机路径、设备标识、签名文件或凭据。更新 gradle.properties 的 appVerName、CHANGELOG.md 和 docs/RELEASE_NOTES_v<版本>.md。
2. 以 GitHub 上一次正式 Release 为对比基准，跳过仅本地标签、撤回版和预发布版。先写重点适配的客户端及版本号，再列下载表、新版适配、修复、新增、变更、已知问题、升级注意事项、文件校验、致谢和免责声明。区分独立模块与整合包的客户端版本、实测与待验证范围。不添加「界面预览」。
3. 提交代码后，在本地使用同一正式密钥库 release.jks 构建模块。通过仓库外的 Gradle 用户配置或进程环境提供 releaseStoreFile、releaseStorePassword、releaseKeyAlias、releaseKeyPassword，不在仓库或日志中写入口令。执行 ./gradlew :app:assembleRelease，检查 APK 的 versionName、versionCode 和签名。
4. 同时构建免 Root 包：使用已验证的官方宿主 APK 和本次正式模块，使用 Java 21 执行 LSPatch 487 的 -o <输出目录> -m <模块 APK> <宿主 APK>。保留宿主签名检查，禁用管理器模式。最终用同一本地正式证书签名。文件名沿用 bilibili_<客户端版本>_BiliRoaming_<版本>_lspatch_noroot.apk。
5. 对两份文件执行 apksigner verify --verbose --print-certs 和 zipalign -c 4，核对内嵌模块和宿主字节。自 1.7.7 起，正式证书 SHA-256 为 6a4ff3beccde0c1a3017f77f01eef22b0e8856b4906267d7a4a12920984c4f97。证书不符停止发布。分别计算两个 APK 的 SHA-256。
6. 正常快进推送 main，在对应提交打 v<版本> 标签。标签工作流只做构建检查，不上传正式附件；不要把 CI 快照当作正式安装包。通过 GitHub Releases 页面或 gh release create 上传两份本地签名 APK 和说明。两包未齐不发布。
7. 工作流结束后，核对线上标签提交、最新正式版状态、附件名称、大小及 SHA-256，确认没有被替换。
