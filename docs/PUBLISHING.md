# 发布流程（维护者）

## 1. 准备发布

1. 更新 `gradle.properties` 的 `appVerName`（如 `1.7.4`）。
2. 更新 `CHANGELOG.md`，新增 `docs/RELEASE_NOTES_v<version>.md`。
3. 重新生成性能对比图（可选）并放入 `imgs/`。

## 2. 构建产物

```bash
./gradlew assembleRelease \
  -PreleaseStoreFile=/path/to/release.jks \
  -PreleaseStorePassword=****** \
  -PreleaseKeyAlias=****** \
  -PreleaseKeyPassword=******
```

产物：`app/release/BiliRoaming_<version>.apk`（Xposed 模块）。

### 免 root 整合包（可选）

```bash
java -jar lspatch.jar -m app/release/BiliRoaming_<version>.apk \
  -o out -l 2 -k release.jks <storePass> <alias> <keyPass> \
  bilibili_<clientVersion>.apk
```

产物重命名为 `bilibili_<clientVersion>_BiliRoaming_<version>_lspatch487_noroot.apk`。

## 3. 提交与打标签

```bash
git add -A
git commit -m "发布 <version>：<简要说明>"
git tag -a v<version> -m "BiliRoaming_next <version>"
git push origin main
git push origin v<version>
```

## 4. 创建 GitHub Release

```bash
gh release create v<version> \
  --title "<version>" \
  --notes-file docs/RELEASE_NOTES_v<version>.md \
  BiliRoaming_<version>.apk \
  bilibili_<clientVersion>_BiliRoaming_<version>_lspatch487_noroot.apk
```

或在网页端：仓库 → Releases → Draft a new release → 选择标签 → 粘贴说明 → 上传 APK。

> 注意：`.gitignore` 排除了 `*.apk`，APK 只能作为 Release 附件上传，不要提交进仓库。