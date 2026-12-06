# 安卓应用内更新

Release 版启动时检查版本。发现新版会显示版本和发布说明。点「立即更新」后，ClawMate 下载 APK，核对包名、版本号和签名，再打开 Android 安装界面。首次可能需要开启「允许来自此来源」，返回 ClawMate 后会继续安装流程。由 Android 显示最后的安装确认。

## 默认更新地址

两条分发渠道通过 GitCode 文件 API 读取 `main` 分支的固定清单。检查失败时读取 GitHub `main` 分支上同一路径的镜像。每次发布更新这两份仓库里的版本信息。

- 体验版 `com.clawmate.experience` 使用 `update.json`。用 `-PclawmateExperienceVersionCode` 设置内部版本号，用 `-PclawmateExperienceBetaSequence` 设置 beta 序号。 [体验版更新清单](https://api.gitcode.com/api/v5/repos/januskairos/clawmate-android/raw/update.json?ref=main) · [旧版体验版入口](https://raw.gitcode.com/januskairos/clawmate-android/raw/main/update.json)
- 标准 Release `com.clawmate.app` 使用 `updates/release.json`。用 `-PclawmateReleaseVersionCode` 和 `-PclawmateReleaseVersionName` 设置版本。首次提供可升级版本前，清单以 `versionCode: 0` 表示暂无更新。 [标准 Release 更新清单](https://api.gitcode.com/api/v5/repos/januskairos/clawmate-android/raw/updates/release.json?ref=main)

发版时先用该渠道原有证书签名并发布 APK，验证公开下载后，再更新对应清单的 `packageName`、`versionCode`、`versionName`、`notes`、`downloadUrl` 和 `size`。`size` 填 APK 的实际字节数，`versionCode` 必须高于同一包名下所有已分发的版本。最后用仍安装旧版的手机验证启动提示、下载和系统覆盖安装。

自建渠道或调试包可以通过 `-PclawmateAndroidUpdateUrl` 指定专用 HTTPS 清单。Release 的空白设置会使用该包名的默认清单。历史上未内置更新地址的安装包，需要先用对应包名和签名的新版手动覆盖安装一次。

## 使用蒲公英作为更新服务

1. 在[蒲公英](https://www.pgyer.com/)注册并登录，点击「发布」，上传手里现有的、已签名的 ClawMate 体验版 APK。进入应用详情记录该应用的 `appKey`，在「API 信息」取得 API Key。也可以先创建空白应用再上传。请选择允许安装的分发设置，本文流程用于允许公开下载的安装包。[上传说明](https://www.pgyer.com/doc/view/app_upload) · [API 鉴权与 appKey](https://www.pgyer.com/doc/view/api)
2. 部署 [更新服务代码](../tools/pgyer-update/worker.mjs)。例如在 Cloudflare 控制台「Workers & Pages」创建 Worker，用这个文件替换默认脚本，部署后到「Settings → Variables and Secrets」添加以下配置。选择目标手机能访问的 HTTPS 域名。[Worker 密钥配置](https://developers.cloudflare.com/workers/configuration/secrets/)

   | 变量 | 值 |
   | --- | --- |
   | `PGYER_API_KEY` | 类型选 Secret，填蒲公英 API Key |
   | `PGYER_APP_KEY` | 蒲公英应用的 `appKey` |
   | `ANDROID_PACKAGE_NAME` | 体验版填 `com.clawmate.experience` |
   | `PGYER_CHANNEL_KEY` | 有单独的蒲公英分发渠道时选填 |

3. 打开 `https://<更新域名>/android?packageName=com.clawmate.experience&versionCode=1` 检查配置。若已发布高于 1 的可下载版本，应返回版本信息。对应版本已经是最新时返回 HTTP 204。请用目标手机的实际网络测试。响应的下载链接是短期凭据，按蒲公英文档管理。[蒲公英检查更新接口](https://www.pgyer.com/doc/view/api_version)
4. 向已有的体验版打包命令加上 `-PclawmateAndroidUpdateUrl=https://<更新域名>/android` 与 `-PclawmateExperienceBetaSequence=<下一期序号>`。用实际 APK 的 `versionCode` 确认其高于所有已分发的版本。可将公开更新地址放在本机的 `GRADLE_USER_HOME/gradle.properties`，属性名为 `clawmateAndroidUpdateUrl`。体验版模型配置和签名流程沿用原发布设置。[Release 构建与签名](../tools/arkui-x/README.md)
5. 对 APK 用原来的发布证书签名，检查包名、证书及 `versionCode`，上传到蒲公英的同一个应用并发布。用户从安装页手动覆盖安装这次的包，后续即可通过应用内弹窗升级。

### 用蒲公英发布新版

每次增加体验版序号，使用同一更新地址打包并签名。将 APK 上传到同一个蒲公英应用，填好更新说明，发布并设为「当前版本」。使用单独分发渠道的，发布到已配置的渠道。用一台仍安装前一版的手机重新启动 ClawMate，核对弹窗、下载、安装确认及更新后的版本号。[蒲公英版本管理](https://www.pgyer.com/doc/view/app_version_management)

遇到下载失败可在弹窗点「重试」，App 会重新向服务请求临时下载链接。

如果通过 `scripts/build-shared.ps1` 或 `scripts/build-shared.sh` 构建，可在调用前设置环境变量 `ORG_GRADLE_PROJECT_clawmateAndroidUpdateUrl` 和 `ORG_GRADLE_PROJECT_clawmateExperienceBetaSequence`，Gradle 会读入同名属性。
