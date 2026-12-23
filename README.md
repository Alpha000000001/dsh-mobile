# DSH-Mobile

个人自用的独立 Android App：在 App 私有目录里用 proot 运行 Debian 13（aarch64）+ Node.js 24 + DeepSeek Harness（DSH）0.3.0-rc.4，并用 WebView 显示 DSH Web GUI。不是 DeepSeek 官方客户端。

## 特性

- 不依赖 Termux；Termux 里原来的 DSH 可以保留作后备。
- 首次启动从本仓库的 GitHub Release 下载精简运行环境（约 535 MB，解压约 1.6 GB）；支持断点续传与 SHA-256 校验，不在手机上编译。
- 仅支持 arm64 Android，minSdk 28、targetSdk 28，**仅侧载**（不能上架 Google Play）。targetSdk 28 是让 App 能执行私有目录里的 proot/Debian 程序的必要妥协。
- 共享目录：请求存储权限后，只把 `内部存储/DSH-Workspace` 挂载为 `/workspace`；其他手机目录不挂载。
- 精简核心不含 Office 平台组件（约 231 MB），可在 App 菜单里按需下载安装。
- 启用了 DSH 的朗读（read-aloud）和语音输入（voice-input）bundle；语音输入首次使用时请求麦克风权限。
- 支持导入本地迁移包，恢复旧会话、配置、`AGENTS.md` 规则和登录状态。
- 不提供浏览器自动化 / 电脑操作 / 控制手机其他 App；模型推理需要联网。

## 运行环境包

环境包不放在源码仓库里，而是作为 GitHub Release 附件发布，App 通过下面两个文件拉取：

- `dsh-mobile-manifest.json`：`env` 与 `office` 两个条目的 `file`、`size`、`sha256`。
- `dsh-mobile-env-arm64.tar.gz`：精简运行环境（DSH + Node + Debian，已移除 Office 平台包，启用了语音 bundle）。
- `dsh-mobile-office-arm64.tar.gz`：按需的 Office 平台组件（`libreoffice-kit-linux-arm64-glibc`）。

App 固定从 `https://github.com/Alpha000000001/dsh-mobile/releases/latest/download/` 读取清单和附件。换用别的仓库时需要修改 `Engine.java` 中的 `RELEASE_BASE`。

## 迁移包

迁移包包含个人会话、配置和登录凭据，**不提交到本仓库**。App 首次安装运行环境后会检查：

`内部存储/DSH-Workspace/DSH-Mobile/migration/dsh-state.tar.gz`

存在则自动导入；也可以在 App 菜单里手动选择迁移包（手动导入会覆盖 App 内现有会话与配置）。迁移包只在用户自己的手机上生成和保存，导入成功后建议删除。

## 构建

本地：

```sh
./gradlew --no-daemon :app:assembleRelease
```

产物是未签名 APK；正式构建由 GitHub Actions（`.github/workflows/android.yml`）在推送 `v*` 标签时自动完成，用以下 Secrets 签名：

- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

签名与旧版 `ink.dsh.mobile` 保持同一把密钥，后续版本可以覆盖安装。工作流在标签构建时创建 Release 并上传 APK；环境包和清单由维护者另行上传到同一 Release。

## 目录

- `app/`：Android（Java）源码、proot 资产、鲸鱼图标。
- `.github/workflows/android.yml`：构建、签名、发布。
- `LICENSES/`：随 App 一同分发的第三方许可/声明。

## 许可与声明

- 鲸鱼标志来自 DeepSeek Harness 的 `FishLogo`（MIT），许可见 `LICENSES/Whale-LICENSE.txt`。
- 运行环境包含 DeepSeek Harness（MIT）及其依赖、Debian 用户态和 Node.js；它们各自的许可在环境包内。
- `app/src/main/assets/proot/` 中的 proot 相关二进制来自 Termux 软件包（GPL-2.0）；见 `LICENSES/PROOT-NOTICE.md`。
- 本项目是个人自用构建，不提供任何担保；使用模型产生的费用由用户自己的 DeepSeek 账号承担。
