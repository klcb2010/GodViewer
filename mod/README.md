# mod/ — 本地定制层

仓库主树与上游 [tobbytian/GodViewer](https://github.com/tobbytian/GodViewer) 保持一致，
**所有本地改动都放在这个目录里**，构建前由 `apply.sh` 注入。这样上游同步永远是
"主树零冲突"，只有被覆盖的文件需要人工看一眼。

## 目录

```
mod/
├── apply.sh                     # 注入入口（CI 与本地构建前必跑）
├── sync_upstream.sh             # 定时同步上游（保护 README / mod / .github）
├── files/                       # 22 个完整文件快照，覆盖到仓库同名路径
│   └── app/src/...
├── patch/
│   ├── patch_build_gradle.py    # 幂等注入 versionName/versionCode 覆盖（不整文件覆盖 build.gradle）
│   ├── set_version.py           # 写入最终版本号
│   └── version.sh               # 计算版本号：上游 x.y.z + 本地递增小数点
├── files.manifest               # 每个被覆盖文件在上游基线时的 sha256（漂移检测）
├── delete.list                  # 构建时从主树删除的文件（例：旧的 ic_stat_godviewer.xml）
├── workflows/ci.yml             # 发布用 workflow（apply.sh 安装到 .github/workflows/）
└── ci-mirrors.gradle            # Maven 镜像 init script（apply.sh 安装到 .github/）
```

## 注入了什么

| 功能 | 文件 |
|---|---|
| 编辑模式开关：翻转语义 + 幂等 + 多 Activity 刷新 | `EditMode.kt`、`EditModeTouchInterceptor.kt`、`TargetControlReceiver.kt`、`HostControlReceiverImpl.kt`、`HostControlBridge.kt`、`HostControlNotifier.kt` |
| 模块总开关 | `ModuleGate.kt`、`HostPrefs.kt`、`HostPrefsNames.kt`、`HomeFragment.kt`、`fragment_home.xml`、`strings.xml` |
| 红框布局视图 | `RedFrameOverlay.kt`、`ActivityLifecycleHooker.kt`、`SelectedViewHighlight.kt` |
| 上帝模式同款右侧精准定位条 | `ViewPickBar.kt`、`drawable-xhdpi/pickbar_*.png` |
| 更新源改到本仓库 + 首页 GitHub/Telegram/捐赠 链接栏移除 + 通知 largeIcon 用彩色 app 图标 | `shared/Constants.kt`、`host/ui/HomeFragment.kt`、`fragment_home.xml`、`HostControlNotifier.kt`、`PopupDetectNotifier.kt` |
| APP 图标（含自适应图标前景/背景） | `mipmap-*/ic_launcher*.png`、`drawable-nodpi/ic_launcher_foreground.png`、`drawable/ic_launcher_background.xml` |

`app/build.gradle` **不整文件覆盖**（上游版本号写在里面），只由 `patch_build_gradle.py`
改三行：debug 的 `versionCodeOverride` / `versionNameOverride` / `BuildConfig.VERSION_NAME`，
让 CI 产物的版本号显示为 `5.4.3.1` 这种四级形式。

## 版本号规则

```
上游 RELEASE_VERSION_NAME = "5.4.3"
  本地第 1 次构建 -> 5.4.3.1    versionCode = 14001
  本地第 2 次构建 -> 5.4.3.2    versionCode = 14002
上游升到 "5.4.4"
  下一次构建     -> 5.4.4.1    versionCode = 14001
```

真值来源是 git tag `v<上游版本>.<序号>`，没有额外的状态文件，CI 重跑/换机器结果一致。

## 本地构建

```bash
bash mod/apply.sh                                    # 注入
./gradlew :app:assembleDebug                         # 构建（版本号用上游原值）
# 想指定版本号：
GV_VERSION=5.4.3.1 GV_CODE=14001 bash mod/apply.sh
```

## 上游漂移

`files.manifest` 记录了每个被覆盖文件在上游基线（commit `38b95e4d`）时的 sha256。
上游改动这些文件后，`apply.sh` 会打：

```
[mod][WARN] upstream drifted: app/src/.../EditMode.kt （我们的快照会覆盖上游的这次改动，请人工核对）
```

看到这条说明要手动把上游的新逻辑合并进 `mod/files/` 里的那份快照。
