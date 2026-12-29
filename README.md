# 双开空间 v3.2

安卓应用双开：原应用 + 1 个分身，账号数据完全隔离，
通知正常，签名不变。不联网，不收集数据。约 121 KB。

v3.2 取消双开/卸载分身修复（用户报告无法直接取消双开）：取消双开改走双开空间前台页（暂停预检、HMAC 认证/配对不一致双重确认、系统卸载确认前台拉起、进度核实、失败重试/系统设置/复制日志）；资料所有者主动解除卸载类工作政策限制（DISALLOW_UNINSTALL_APPS/DISALLOW_APPS_CONTROL）与单应用 uninstall-blocked，冻结分身先解冻；PackageInstaller 卸载+状态回调，记录只在核实分身消失后清理，快捷方式核实后才禁用；内部版长按取消双开走同一前台页。双开/分享/删除主流程未改动。
v3.1 全面审计与完善（用户确认双开成功后）：设置页把「关闭并删除双开空间」与「卸载本应用」收在一个地方并讲清顺序——直接卸载不会删空间，必须先删空间，删完成功页一键卸载恢复无「个人 / 工作」标签原样；跨空间分享：注册图片/文本 SEND 跨资料过滤器并解除分享限制，分身截图可在工作相册分享到个人版应用，内部版新增「把截图发到个人版」选图发送，设置/帮助有入口说明；诊断日志日常只读轮询不再刷屏（只记高延迟/失败），缓冲扩到 200 条。双开主流程（前台进度页+PackageInstaller+分包校验+安装政策解除+确认流程）未改动。
v3.0 工作政策安装限制修复（真机截图：系统「安装未知应用」页显示「已被工作政策禁用」）：我们是资料所有者，创建完成/内部进程启动/双开预检时主动 clearUserRestriction 解除 DISALLOW_INSTALL_UNKNOWN_SOURCES（及 _GLOBALLY、DISALLOW_INSTALL_APPS），已有资料覆盖更新后打开一次即迁移、不用重建；解除后引导页的开关可点，仍被锁死（如设备所有者全局限制）时主按钮改走系统确认页、不再把用户送到死开关；诊断页/日志显示安装政策状态与清除结果。
v2.9 安装确认流程修复（真机日志：Muse 校验通过、session 提交、status=-1 待确认、150 秒超时）：双开前预检内部 canRequestPackageInstalls，未授权先在进度页引导到系统「安装未知应用」页授权（只需一次），回来点继续双开；系统确认 Intent 不再由广播接收器后台拉起（Android 15 可能静默拦截），改由前台进度页拉起+高优先级通知兜底，进度页显示等待系统确认秒数与「重新打开确认页」；安装等待延长到 300 秒、每 5 秒轮询已装入对账；超时不放弃 session，待确认安装持久化，迟到成功在刷新时对账成双开成功。
v2.8 分包校验修复（真机日志：磁力搜索神器 splits=4，base 可读但 split_config 分包 getPackageArchiveInfo 返回 null 被误杀）：base 严格校验包名；分包 archive 非空时包名必须一致，archive 为 null 时要求与 base 同一 /data/app 目录且文件名为 split_* 才接受，签名/包名一致性交 PackageInstaller 系统校验；每份文件校验决策全日志。跨资料交互未授权（canInteract=false）时记住状态直接走隐式转发，不重复尝试刷日志（设置里可授权）。
v2.7 应用内删除空间修复（用户报告删除不管用、系统设置找不到移除入口）：删除前新鲜暂停检测，暂停时弹卡片一键开启工作应用并继续删除，暂停页新增删除入口；配对不一致不再堵死删除，改由用户在双开空间内双重确认后执行；删除页拉起失败转 Messenger 唤醒兜底；wipeData 改普通标志优先、异常汇总上屏；系统兜底文案改 Pixel 正确路径（设置 → 密码、通行密钥和账号 → 顶部移除工作资料）；删后轮询检测并提示可卸载应用恢复原样。
v2.6 配对恢复修复（用户卸载重装日常版后报告配不上对、一直跳、死机）：配对冲突抽屉每会话只弹一次（旧版确认/取消都复位 shown，刷新回来就重弹成循环），冲突结果缓存 5 分钟不再反复拉起内部页，刷新 600ms 合并防风暴；重新配对改单飞+失败冷却（5/15/60 秒），Intent 只带指纹+nonce（旧版把新密钥明文放进隐式 Intent，已修复），内部确认后新密钥经 Messenger 送达核对指纹落盘并验证列表；主页静态恢复卡（重新配对/打开内部版重置配对/复制日志，失败两次后给系统移除工作资料兜底）；内部版新增「重置配对」清旧密钥走首次配对；诊断页显示配对状态/尝试/失败/冷却，日志带 reason=key_mismatch/bind_timeout/confirm_cancelled。
v2.5 删除空间修复：删除改走双开空间前台确认页同步执行（不再经 Messenger 给可能被 freezer 冻结的内部进程），wipeData 现行签名+降级尝试、异常上屏、系统设置移除兜底；删后个人版自动清理状态并可重新创建（配对密钥轮换）；冻结/解冻超时唤醒重试。
v2.4 前台双开架构（真机日志驱动）：双开改由双开空间前台进度页+前台服务执行，个人版带入 APK 路径/URI，PackageInstaller 为主安装法（installExistingPackage 因 affiliated 限制恒失败已删除），Messenger 操作前先唤醒内部进程防 cached-app freezer 缓冲。
v2.3 克隆挂起修复（真机日志驱动）：内部服务非阻塞化（受理/状态/自检内存快照即时应答，不再被克隆拖死），大型/分包应用跳过系统直装、直走 PackageInstaller 整组安装，轮询退避+单飞，卡住恢复引导与独立重新检测，内部日志可经桥拉取。
v2.2 双开超时修复：克隆改后台异步执行 + 状态轮询（180 秒，
进度显示已等待秒数、可后台等待、重开恢复），
installExistingPackage 60 秒看门狗，失败/超时转
PackageInstaller base+split 分包兜底安装（新增
REQUEST_INSTALL_PACKAGES 权限，资料所有者通常免确认），
诊断含最近双开结果与内部日志回传。
v2.1 全面审计优化：HMAC 配对认证、密钥不进隐式 Intent、
Pixel/AOSP 适配（深色主题、主题图标、暂停工作应用）、
无障碍与性能修复。审计详情见 ARCHITECTURE.md。

## 使用

见 `~/workspace/your_files/双开空间使用说明.md`。
日常只用不带角标的那份：分身 / 添加 / 设置三个页签，
点 ＋ 添加分身，长按分身管理。

3 个以上账号需要虚拟多开引擎，评估结论与计划见
[ARCHITECTURE.md](ARCHITECTURE.md)：做成独立实验 APK，
不并入稳定版。

## 构建

手工构建，不依赖 Gradle/AndroidX：

```bash
bash build.sh
```

前置：JDK 17（默认 `~/tools/jdk17`）、Android SDK
platform 34 + build-tools 34.0.0（默认 `~/tools/android-sdk`）。
产物 `双开空间.apk`，用项目内 `dualspace.keystore` 签名
（更新必须同密钥覆盖安装，不要卸载旧版）。

## 源码结构

- `MainActivity` — Parallel Space 式 UI（分身网格/添加/设置/向导/内部版）
- `Channel` — 个人版跨空间通道（Messenger 主通道 + 直达/转发/内部版兜底）
- `WorkService` — 双开空间内部操作服务（配对密钥认证）
- `BridgeActivity` — 跨空间桥（bind/op/pair_reset 三模式）
- `Helper` — 资料检测、通道注册、克隆/冻结/卸载/删除
- `Ui` — 自绘组件（抽屉菜单/确认框，避开小米吞 AlertDialog 菜单的坑）
- `DiagLog` — 诊断日志（设置 → 诊断与日志可复制）
- `ShortcutActivity` — 桌面分身快捷方式入口
- `legacy-v1/` — v1.x 源码备份

包名 `com.yibo.dualspace`，minSdk 28，targetSdk 34，
权限 QUERY_ALL_PACKAGES / REQUEST_DELETE_PACKAGES /
INTERACT_ACROSS_PROFILES / REQUEST_INSTALL_PACKAGES /
FOREGROUND_SERVICE(+DATA_SYNC) / POST_NOTIFICATIONS，无 INTERNET。
