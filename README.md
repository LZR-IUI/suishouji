# 随手记 Android

自用的手机记事本。界面是打包进 `assets/index.html` 的单页应用，原生层负责三件网页做不到的事：

- **通知自动记账**：读取支付宝、微信的支付/收款通知，解析金额与收支方向，写入待同步队列，进 App 时回填到「资金」。
- **自动更新**：查 GitHub Releases 的最新版本，比对 `versionCode`，下载 APK 并拉起安装。
- **相机/相册/录音**：WebView 的文件选择与麦克风权限。

## 安装

1. 打开 Releases，下载最新的 `suishouji-<versionCode>.apk`。
2. 允许「安装未知来源应用」后安装。
3. 首次打开会提示开启通知使用权：设置 → 通知 → 通知使用权 → 随手记 → 打开。
4. 顺手在「⋯ → 后台保活设置」里把随手记加入电池优化白名单，否则国产 ROM 会杀进程导致漏记。

## 自动记账怎么工作

1. 支付宝/微信在通知栏弹出「支付成功 ¥35.50」「收款到账 12.00 元」这类通知。
2. `PayListenerService` 收到后交给 `PayParser`：用金额正则 + 收支关键词判定方向，提取商户名。
3. 解析结果落到 `SharedPreferences` 的待同步队列（WebView 没运行也不会丢）。
4. 下次进入 App（或 App 在前台时收到广播），页面调用 `AndroidNative.drain()` 取走队列，写入本地账单并标记为「自动」。

识别不到的（新版通知文案、被折叠的通知、非支付类消息）不会记录，也不会污染数据。原文会存进 `src` 字段，必要时可核对。

## 发布新版本

```bash
git tag v1.2.0
git push origin v1.2.0
```

GitHub Actions 会自动构建签名 APK 并发布 Release。App 启动时会静默检查，也可以从「⋯ → 检查更新」手动触发。

`versionCode` 由 tag 换算：`v1.2.0` → `10200`。同一 `versionCode` 的包无法覆盖安装，改版本号必须改 tag。

## 签名

仓库内的 `keystore/app.jks` 是自用签名（密码写在构建脚本里），首次构建时由 Actions 生成并提交。**不要用它签任何对外发布的应用**。

## 结构

```
app/src/main/assets/index.html          界面（单文件，可直接用浏览器打开调试）
app/src/main/java/com/iui/suishouji/
  MainActivity.kt                       WebView 容器 + JS 桥
  PayListenerService.kt                 通知监听
  PayParser.kt                          通知文本 -> 收支
  PayQueue.kt                           待同步队列
  UpdateManager.kt                      GitHub 版本检查与安装
.github/workflows/build.yml             打 tag 自动出包
```