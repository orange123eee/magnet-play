# 极速磁力播 (MagnetPlay)

原生 Android 磁力下载与在线边下边播应用（Kotlin + C++ `libtorrent4j` + Media3 `ExoPlayer`）。

## 核心特性

- **高速 P2P 引擎**：内置原生 C++ `libtorrent4j 2.1.0-39`（DHT / PEX / LSD / UPnP / NAT-PMP / uTP），默认 60/s 建连速率与 200 最大连接数。
- **Tracker 智能加速**：内置 20 个优选公共 Tracker，支持自动注入、单任务/全局一键重连加速，以及在线拉取更新 `ngosang/trackerslist`。
- **即点即播 / 边下边播**：内置本地 `127.0.0.1` HTTP/1.1 `206 Partial Content` 流媒体服务，自动开启顺序下载并优先抢占文件头 2 MB 与尾部 1 MB（MP4 `moov` 索引），拖拽进度条采用 +12 分片滑动预读。
- **沉浸手势播放器**：硬件加速 ExoPlayer，支持左右滑动调进度预览、左滑亮度、右滑音量、双击快退/快进 10 秒/暂停、长按 2× 倍速、0.5×–3.0× 变速、画面比例切换、锁屏、断点续播与外部播放器（VLC / MX Player）直连。
- **体验细节**：
  - 打开 App 自动检测剪贴板磁力链接，支持批量添加 `magnet:?` 与裸 40 位 hex / 32 位 Base32 InfoHash
  - 支持直接从浏览器打开 `magnet:` 链接与 `.torrent` 种子文件，或通过系统分享导入
  - 多文件种子勾选器（一键「仅选视频 / 全选 / 全不选」，视频行可独立直播）
  - 实时速度曲线 Sparkline、前台常驻通知栏（含全部暂停/继续/关闭）
  - 限速、并发数、仅 Wi-Fi 下载、存储空间指示、Fast-Resume 断点持久化
  - 应用内 SHA-256 校验自动更新

## 下载安装

GitHub Actions 每次推送到 `main` 会自动构建签名 `arm64-v8a` APK 并发布至 Release `latest`：

- APK：`https://github.com/orange123eee/magnet-play/releases/download/latest/MagnetPlay-arm64-v8a.apk`
- 更新清单：`https://github.com/orange123eee/magnet-play/releases/download/latest/update.json`

## 构建与测试

```bash
gradle testDebugUnitTest assembleRelease
```
