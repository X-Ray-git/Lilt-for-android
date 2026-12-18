# 个人版 Android 发布

`main` 保留上游代码，`codex/custom-enhancements` 用于个人定制。仅向 `X-Ray-git/Lilt-for-android` 推送定制分支和发布标签。工作流校验仓库名、已推送的标签和实际构建提交，再把成功签名的版本发布为 Latest。

## 安装与升级

- 正式版使用 `com.lilt.app` 和个人签名。它与上游同包名，不能共存或直接相互覆盖。迁移前先备份需要保留的数据，卸载会清除应用私有数据。
- 调试版使用 `com.lilt.app.debug`，可与正式版共存。调试版不内置正式版的更新公钥。
- 安装个人版后，应用从本仓库的最新正式 Release 检查更新。下载由用户发起，系统安装器负责确认安装。

## 维护签名

APK 和更新清单使用同一套 Lilt 专用 RSA 密钥。别名为 `lilt`，密钥口令与密钥库口令相同。请在 GitHub 以外另行安全备份密钥库与口令，并限制对仓库和工作流的写权限。

| Actions Secret | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | 密钥库文件的 Base64 文本 |
| `ANDROID_KEYSTORE_PASSWORD` | 密钥库口令 |

只提交 `app/src/release/assets/update_public_key.pem` 公钥。CI 会比对 APK 内公钥、仓库公钥和签名证书的公钥，打包、验签通过后才发布。请勿把私钥、密钥库和口令写入源码、日志、Release 或构建归档。

## 发布流程

1. 在定制分支同步上游并验证改动。保留 `app/build.gradle.kts` 内上游的三段式基础版本，例如 `0.1.1`。更新 `RELEASE_NOTES.md`，这份说明也会显示在应用内。
2. 完成提交，确认 `origin` 指向个人仓库，且工作区干净。使用完整 Git 历史。每个新版本都要有新的提交，以便构建号递增。
3. 推送定制分支，在同一个提交上创建新的 `vX.Y.Z-mod.N` 标签并推送。以下示例用于基于 0.1.1 的第二次定制发布。

```bash
git switch codex/custom-enhancements
git push origin HEAD:refs/heads/codex/custom-enhancements
tag=v0.1.1-mod.2
git tag "$tag" HEAD
git push origin "refs/tags/$tag"
```

4. 在 Actions 中确认 Release 成功，核对远程标签、运行的 head SHA、APK 名称中的九位提交哈希和安装包版本。版本名采用基础版本加短哈希，版本号为完整历史的提交数。CI 会拒绝小于等于前一个正式版的版本号。避免对已发布历史做变基或压缩。
5. 从 Release 下载四份文件。用 `sha256sum -c *.apk.sha256` 检查 APK，用 `apksigner verify --print-certs` 核对证书，使用下列命令验证清单原始字节的签名。清单里的包名、版本、下载链接、字节数和 SHA-256 必须与 APK 相符。

```bash
openssl dgst -sha256 -verify app/src/release/assets/update_public_key.pem -signature update.sig update.json
```

APK 文件名为 `Lilt_android_<基础版本>-<短哈希>+<版本号>_universal.apk`，同时上传对应的 `.apk.sha256`、`update.json` 和 `update.sig`。发布中断时先检查是否存在未完成的草稿。已公开版本的文件和标签应保持不变，修复通过下一次发布交付。
