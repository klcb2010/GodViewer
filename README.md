# GodViewer（魔改版）

基于 [tobbytian/GodViewer](https://github.com/tobbytian/GodViewer) 的个人定制版：主树与上游保持一致，所有改动都放在 `mod/` 目录，构建时注入。

- **下载**：[Releases](https://github.com/klcb2010/GodViewer/releases)（固定签名，可直接覆盖升级）
- **环境**：LSPosed（libxposed API 102），Android 8.0+（minSdk 23）
- **许可**：GPL-3.0，与上游一致

> ⚠️ 从 5.4.3.3 及更早版本（debug 签名）升级到 5.4.3.4+ 需要**先卸载一次**，之后都能正常覆盖安装。

---

## 相对上游的改动

### 编辑模式

- **开关翻转语义**：通知上的主按钮显示「开启编辑 / 退出编辑」，点一次切换一次；原来只有开启路径，退出要绕别的地方。
- **状态更可靠**：切换幂等，多 Activity / 分屏 / Activity 重建时会把所有存活界面一起刷新，不再出现「按钮显示已开、实际没生效」。

### 红框布局视图

编辑模式开启时，在 decorView 上盖一层自绘 overlay，把当前界面所有可见控件的边框统一描成红色（效果类似开发者选项里的「显示布局边界」），选中控件另外用 3dp 红框标出。

- 不改目标 View 的 background / foreground，完全独立绘制；
- 只遍历可见且有尺寸的节点，单帧上限 4000 个，刷新约 8fps，避免大列表卡顿；
- overlay 自身参与命中与节点采集时会被跳过。

### 模块总开关

首页新增一行总开关。关掉后目标进程完全不注入（`ModuleGate` 拦截），适合临时排除本模块排查问题。

### 精准定位条（对标上帝模式）

点选控件后不立刻弹属性框，先在**屏幕右侧**浮出一条竖条，版式照抄 Xposed-GodMode 的 `layout_node_selector.xml`：

```
┌────────┐
│   ║    │  ← 竖直 SeekBar：按先序遍历在整屏节点间移动，拖到哪选中哪个
├────────┤
│   ⊘    │  ← 屏蔽当前控件（仅当前进程，GONE）
│   ↩    │  ← 撤销上一次屏蔽
│   ⇄    │  ← 面板左右换边，避开被遮挡区域
│   ↑    │  ← 上一个节点
│   ↓    │  ← 下一个节点
└────────┘
```

- 白底 8dp 圆角、64dp 宽 × 420dp 高、贴右居中，图标直接用上帝模式仓库里的原图；
- 面板整体不参与命中判定，触摸整段放行给面板自身；
- **再次点击当前已选中的那个控件** = 打开属性编辑弹窗（上帝模式没有属性弹窗，这是本模块自己的入口）。

### 其他

- **APP 图标**：已替换（含 Android 8+ 的自适应图标前景/背景，圆形遮罩下人物完整不裁头）。
- **通知图标**：状态栏小图标是单色人像剪影（系统强制单色）；通知卡片的大图标用彩色应用图标。
- **首页链接栏**：移除了底部的 GitHub / Telegram / 捐赠 三个按钮。
- **检查更新**：更新源指向本仓库的 Releases，不再检查上游。

---

## 版本号规则

上游 `app/build.gradle` 里的 `RELEASE_VERSION_NAME` 是基线，本地构建在它后面加一位序号：

```
上游 "5.4.3"
  本地第 1 次构建 -> 5.4.3.1   versionCode = 14001
  本地第 2 次构建 -> 5.4.3.2   versionCode = 14002
上游升到 "5.4.4"
  下一次构建     -> 5.4.4.1   versionCode = 14001
```

真值来源是 git tag `v<上游版本>.<序号>`，不依赖任何本地状态文件，CI 重跑或换机器算出来的结果一致。

## 自动构建与发布

推送 `main`（纯 `.md` 改动除外）会自动构建并发 Release；也可以手动 `workflow_dispatch`（`mode=build` 只构建不发）。

构建流程：

```
checkout → mod/apply.sh（注入定制）→ 算版本号 → 写版本号
        → assembleDebug → apksigner 用固定 keystore 重签 → 发 Release
```

APK 文件名 `GodViewer-<版本>.apk`，签名证书 SHA-256：
`c8840a4124c6448b6d5127be088a61e726377e129ff25bd570846f85c83f96e1`

## 上游同步

每天北京时间 04:00 自动拉取上游并合并，**主树冲突取上游、这四个路径永远保留本仓库版本**：

```
README.md  README.en.md  mod/  .github/
```

## 本地构建

```bash
bash mod/apply.sh          # 注入 mod/files 里的定制
./gradlew :app:assembleDebug
```

`mod/` 的结构、注入清单、漂移检测机制见 [mod/README.md](mod/README.md)。

---

## 致谢

- 上游：[tobbytian/GodViewer](https://github.com/tobbytian/GodViewer)（作者 hhvvg / tobbytian）
- 定位条版式与图标来源：[Xposed-GodMode](https://github.com/kaisar945/Xposed-GodMode)
