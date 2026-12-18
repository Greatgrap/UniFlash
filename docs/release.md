# 构建与发布

## 本地

需要 JDK 21、Android SDK Platform 37.1 和 Build Tools 37.0.0。把 `ANDROID_HOME` 指向 SDK 目录，或在 `local.properties` 中配置 `sdk.dir`。

```sh
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

默认生成 `app/build/outputs/apk/release/app-release-unsigned.apk`。如需本地签名，将 `keystore.example.properties` 复制为根目录下的 `keystore.properties`，配置 `storeFile`（相对项目根目录或绝对路径）、`storePassword`、`keyAlias`、`keyPassword`。使用签名配置时输出 `app-release.apk`。请自行离线备份私钥和密码。

## 自动发布

`main`、`next` 的提交及 PR 会触发测试、Lint 和未签名构建。要发布，先更新 `app/build.gradle.kts` 的 `versionName` 和递增的 `versionCode`，提交并推送。然后在目标提交打与版本一致的标签，例如：

```sh
git tag -a v0.4.11 -m "UniFlash v0.4.11"
git push origin v0.4.11
```

仅 `v主版本.次版本.修订号` 且与 APK 元数据版本一致的标签才能发布。GitHub Actions 在独立的 `release` 环境中对齐、签名并检查证书，生成 APK 和 `.sha256` 文件，创建同名 GitHub Release。不要重用已发布的版本标签。

维护者需在 GitHub 仓库 Settings → Environments → `release` 中限制仅 `v*` 标签部署并设置以下 Secrets：

| Secret | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | 密钥库文件的单行 Base64 |
| `ANDROID_STORE_PASSWORD` | 密钥库密码 |
| `ANDROID_KEY_ALIAS` | 签名条目别名 |
| `ANDROID_KEY_PASSWORD` | 私钥密码 |

上游正式签名证书 SHA-256：`7029963d9dfd6478301a86621b48fb11427a7af544e2f0ed88b03d8c5bfe0964`。Fork 若使用自有签名，需要同步修改工作流中的证书指纹。

```sh
sha256sum -c UniFlash-v0.4.11.apk.sha256
apksigner verify --print-certs UniFlash-v0.4.11.apk
```
