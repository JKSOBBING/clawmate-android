# 安卓应用内更新

体验版启动时检查版本。发现新版会显示版本和发布说明。点「立即更新」后，ClawMate 下载 APK，核对包名、版本号和签名，再打开 Android 安装界面。首次可能需要开启「允许来自此来源」，返回 ClawMate 后会继续安装流程。由 Android 显示最后的安装确认。

## 发布当前体验版

使用 `-PclawmateExperienceRelease=true` 构建 Release APK，生成 `com.clawmate.experience`，版本名为 `Clawmate-Android-beta.3`，内部版本号为 `29`。这个选项也可通过环境变量 `ORG_GRADLE_PROJECT_clawmateExperienceRelease` 传入构建脚本。打包时使用原体验版签名和已发布的模型配置。

先上传签名 APK，再将签名后文件的下载地址和实际字节数写入 `update.json`。将更新清单同步到 GitCode 和 GitHub 的 `main`，原有体验版会在下次启动时发现更新。当前体验版默认使用 [GitCode 更新清单](https://raw.gitcode.com/januskairos/clawmate-android/raw/main/update.json)。发布后用已配置更新地址的旧版验证检查、下载和覆盖安装。

## 蒲公英配置

1. 在[蒲公英](https://www.pgyer.com/)注册并登录，点击「发布」，上传手里现有的、已签名的 ClawMate 体验版 APK。进入应用详情记录该应用的 `appKey`，在「API 信息」取得 API Key。也可以先创建空白应用再上传。请选择允许安装的分发设置，本文流程用于允许公开下载的安装包。[上传说明](https://www.pgyer.com/doc/view/app_upload) · [API 鉴权与 appKey](https://www.pgyer.com/doc/view/api)
2. 部署 [更新服务代码](../tools/pgyer-update/worker.mjs)。例如在 Cloudflare 控制台「Workers & Pages」创建 Worker，用这个文件替换默认脚本，部署后到「Settings → Variables and Secrets」添加以下配置。选择目标手机能访问的 HTTPS 域名。[Worker 密钥配置](https://developers.cloudflare.com/workers/configuration/secrets/)

   | 变量 | 值 |
   | --- | --- |
   | `PGYER_API_KEY` | 类型选 Secret，填蒲公英 API Key |
   | `PGYER_APP_KEY` | 蒲公英应用的 `appKey` |
   | `ANDROID_PACKAGE_NAME` | 体验版填 `com.clawmate.experience` |
   | `PGYER_CHANNEL_KEY` | 有单独的蒲公英分发渠道时选填 |

3. 打开 `https://<更新域名>/android?packageName=com.clawmate.experience&versionCode=1` 检查配置。若已发布高于 1 的可下载版本，应返回版本信息。对应版本已经是最新时返回 HTTP 204。请用目标手机的实际网络测试。响应的下载链接是短期凭据，按蒲公英文档管理。[蒲公英检查更新接口](https://www.pgyer.com/doc/view/api_version)
4. 用 `-PclawmateExperienceRelease=true` 构建，并用 `-PclawmateAndroidUpdateUrl=https://<更新域名>/android` 覆盖默认更新地址。升级前在 `shared-app/build.gradle` 提高体验版内部版本号，再核对实际 APK 的 `versionCode`。体验版模型配置和签名流程沿用原发布设置。[Release 构建与签名](../shared-frontend/README.md)
5. 对 APK 用原来的发布证书签名，检查包名、证书及 `versionCode`，上传到蒲公英的同一个应用并发布。用户从安装页手动覆盖安装这次的包，后续即可通过应用内弹窗升级。

## 每次发布新版

使用蒲公英渠道时，提高体验版内部版本号，使用同一更新地址打包并签名。将 APK 上传到同一个蒲公英应用，填好更新说明，发布并设为「当前版本」。使用单独分发渠道的，发布到已配置的渠道。用一台仍安装前一版的手机重新启动 ClawMate，核对弹窗、下载、安装确认及更新后的版本号。[蒲公英版本管理](https://www.pgyer.com/doc/view/app_version_management)

未配置更新地址的测试包会跳过更新检查。遇到下载失败可在弹窗点「重试」，App 会重新向服务请求下载链接。

通过 `shared-frontend/build.ps1` 或 `scripts/build-shared.sh` 构建时，可用环境变量 `ORG_GRADLE_PROJECT_clawmateAndroidUpdateUrl` 覆盖更新地址。
