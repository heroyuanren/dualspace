# 双开空间 v2.0 架构与选型决策

用户需求（2026-12-29）：不好用、不会用、BUG 多，要求重构到
Parallel Space / 双开助手 / 双开空间的水平；学习 GitHub 开源项目。
用户曾提出需要 3 个以上账号，随后明确改回「还是双开吧」
（2 个账号），v2.0 以双开做稳、做易用为准，虚拟多开只作
Phase-2 备选记录。目标应用未指定，按通用应用设计。

## 结论先行

- v2.0 主应用继续用 **Work Profile（系统隔离空间）引擎**，
  全面重做 UX 与跨空间通信：Parallel Space 式「分身网格 +
  添加 + 设置」，主流程零技术概念。
- 3+ 账号靠 Work Profile 做不到（原应用 + 1 分身 = 2 个）。
  虚拟容器引擎（BlackBox 系）是唯一能无限多开的开源路线，
  但证据表明它必须做成**独立实验 APK**（targetSdk 28、
  300+ 权限、逐应用兼容），不能并入主应用拖垮稳定版。
 - 本次交付：v2.0 稳定版（覆盖安装，保留已有空间/分身）。
  虚拟多开不进 v2.0；若以后用户再要 3+ 账号，按下方
  Phase-2 路径单独做实验 APK（届时需用户批准构建第三方
  引擎代码，并补齐 JDK 21/SDK 35/NDK 工具链）。

## 三种引擎对比（3+ 账号为决定因素）

| 维度 | Work Profile（现引擎） | 虚拟容器（BlackBox 系） | 重打包改名（TwinnDroid 式） |
|---|---|---|---|
| 账号数 | 2（原+1 分身） | 理论无限（多虚拟用户） | 理论无限（多份安装） |
| 签名 | 原签名不变 | 宿主签名，克隆跑在宿主进程 | 签名被改 |
| 通知 | 系统真通道，可靠 | 宿主转发，ROM 冻结即断 | 系统真通道 |
| 微信/银行/支付 | 多数可跑，少数检测工作资料 | 环境检测/封号风险高，银行无解 | 签名校验直接拒绝 |
| targetSdk | 34（现代） | 必须 ≤28 | 宿主可现代，被改包不变 |
| 权限 | 3 个，无联网 | 300+，含所有文件访问 | 宿主需安装权限等 |
| APK 体积 | 62 KB | +6~10 MB（arm64） | 宿主小，每克隆一份完整 APK |
| Split APK | 系统处理 | 需专门补丁（MaxCloner 已补） | 改写复杂度极高 |
| 维护 | 跟随系统，几乎零维护 | 每代 Android/ROM/应用都要修 hook | 每应用改写规则打地鼠 |
| 许可 | 自研代码 | Apache-2.0（fork） | 见调研 |

## 开源项目调研

### 虚拟容器系（已完成深度调研）

- **FBlackBox/BlackBox**（原版）：Apache-2.0，2.6k stars，
  已解散、源码删除，最后 release 约 2022 年（支持到
  Android 12）。不可直接用，只能用 fork 存档。
- **ALEX5402/NewBlackbox**：当前事实主线 fork，Apache-2.0，
  宣称 Android 5.0–14+（表格称 15+），有真实 issue 证据
  （Android 13 宿主崩、Android 15 Play 商店崩），但无
  主流应用测试矩阵。需 JDK 21。
- **ashiquesheriefofficial-max/maxcloner**：NewBlackbox fork，
  Apache-2.0，文档最好，关键贡献是 **split APK 支持**
  （上游只克隆 base.apk，Play 分发应用缺 native 库）。
  本地只读核查确认：targetSdkVersion=28、compileSdk 35、
  工具链 JDK 21 + SDK 35 + NDK 29 + Gradle 堆 4096m。
  引擎内部包名 `top.niunaijun.blackbox` 不可改名
  （native 按字符串解析），applicationId 可改
  （provider authorities 用占位符）。
- **Black00Z/Blacks-BlackBox**：2026 年新 fork，changelog
  诚实（明说只为自用应用、游戏不支持），样本小。
- **ZENINXOP/BlackBox**：公开/付费双版本，关键修复在
  付费包，HyperOS 宣称无证据——不适合做基座。
- **loongqing/PixelBlackbox**：换 UI 的 fork，引擎无改进，
  UX 参考价值大于引擎价值。
- **asLody/VirtualApp**：代码 2017 年后停更，现行商业授权
  且 README 明文威胁起诉——法律上排除。BlackBox 源于
  VA 谱系，原版解散与版权纠纷有关，是整个谱系的背景风险。
- **VirtualXposed / SpaceCore**：已停滞/许可不明，排除。
  SpaceCore 曾专门修「微信无法运行」，说明微信在容器里
  是需要逐个修的。

集成硬约束（BlackBox 系共通）：Bcore 库 + 宿主在
`attachBaseContext` 初始化；Java 层代理系统服务 + native
hook；宿主必须声明克隆应用可能需要的一切权限（300+）；
targetSdk ≤28 意味着不能上 Play、安装有旧版警告、
HyperOS 对低 target 限制更多；Play Protect 会拦截此类
引擎。兼容性实证：Play 商店容器内会崩、Google 登录常
失败、WhatsApp/Snapchat 有封号警告、微信在 Android 14+
HyperOS 上无任何可核查的登录/推送验证记录、MIUI 严格
UID 校验曾导致社交应用崩溃。

**取舍**：Phase 2 若启动，基座选 NewBlackbox 固定 commit
+ MaxCloner split 补丁，独立 applicationId、targetSdk 28、
侧载实验 APK；先在用户小米 12 Pro 上用现成 fork APK 做
验证尖峰（目标应用登录 + 锁屏推送 30 分钟），核心应用
不过就砍掉。产品内必须明示：实验功能、可能封号、
勿放银行/主账号、卸载宿主即删全部克隆数据。

### Work Profile 系（Shelter / Insular / Island）

- **Shelter**（github.com/PeterCxy/Shelter，GPL-3.0，
  maintenance mode，F-Droid 1.9.1/2023，minSdk 24、
  targetSdk 34）：双 Tab 列表 + 上下文菜单，冻结=
  setApplicationHidden，锁屏自动冻结，桌面解冻快捷方式，
  File Shuttle（DocumentsProvider）。跨资料通信是本系
  最完整的：跳板 DummyActivity + 双向不同 action 的
  跨资料 Intent 过滤器（避免选择器）+ Intent 签名验签 +
  AIDL 服务，回调 Binder 塞进 Intent Bundle 传过界。
  作者明说 MIUI 工作资料实现有问题、不提供支持，其
  字符串甚至提示「MIUI 上无法克隆非系统应用，请先克隆
  应用商店再从里面装」。
- **Island**（github.com/oasisfeng/island，仓库 Apache-2.0
  但 Play 版含 GMS/Firebase 等专有部分，v6.4.2/2025-04）：
  三 Tab、应用状态机、底部操作面板、Open API 用
  PendingIntent 验明调用方、setCrossProfilePackages
  白名单。MIUI 上有克隆被拒、与小米原生双开冲突的长期反馈。
- **Insular**（gitlab.com/secure-system/Insular，
  Apache-2.0，Island 的 FLOSS fork，minSdk 27、
  targetSdk 34）：去专有化、无 INTERNET 权限是可信卖点。
- **Insular Enhanced**（github.com/kailidev/insular-enhanced，
  Apache-2.0）：自述在小米 HyperOS + Android 16 真机验证。
  关键模式：必要权限清单页（含 HyperOS「启动其他应用」
  直达）、目标资料内 PendingIntent 由前台 UI 发送以兼容
  Android 14+ 后台启动限制、FLAG_STOPPED 检测启动被吞、
  全链路 trace 日志 + 失败可见化。**对小米用户最有参考价值。**
- **Silo**（github.com/hawkff/Silo，GPL-3.0，2026 年新 fork）：
  Shelter 功能超集（批量、QS 磁贴、分包安装、锁屏自动
  冻结），另有重打包「Separate copies」最多 36 份并明示
  银行/游戏/封号代价。太新，未经时间检验。
- **Fortress**（github.com/jonaharagon/work-profiles）：
  官方 Connected Apps API 路线（CrossProfileApps +
  用户同意），只能启动自己包名，适合切换而非通用通道。

**已采纳**：跳板 Activity + binder 回传 + 认证（自研
Messenger + 配对密钥，对应 Shelter 的签名+AIDL）；
底部抽屉动作面板（Island）；分身状态徽标/冻结态
（Island 状态机简化版）；解冻启动快捷方式（Shelter）；
诊断日志 + 失败可见化（Insular Enhanced）；无联网
（Insular）。**未采纳（可作后续）**：锁屏自动冻结、
File Shuttle、APK 直装、批量操作、QS 磁贴——先把
添加→打开→冻结→取消闭环做稳。GPL 项目只学模式，
未复制任何代码/字符串/资源。

### 重打包系（TwinnDroid 等）

- **TwinnDroid**（github.com/starlightjulie/TwinnDroid，
  GPL-3.0+附加条款，2026 年新项目）：三引擎拼装——
  重打包克隆（改包名+重签，不限数量）、工作资料沙盒、
  Clone Profile（Shizuku）。重打包用 ARSCLib 改二进制
  manifest/resources.arsc（包名双处、provider
  authorities/自定义权限唯一化、taskAffinity、去
  sharedUserId），逐个 split 改、PackageInstaller
  整组装，apksig v2+v3 签名。UX 亮点：自定义名称/
  角标图标、克隆更新检测、构建前防篡改预警、闪退人话
  归因、签名密钥备份。限制：防篡改/银行/Play Integrity/
  Google 登录必挂，推送错位，微信无实测且机制上高风险。
- **OpenClone**（github.com/Nbill27/openclone，MIT）：
  先合并 splits 再改包名，兼容性说明做得好。
- **ARSCLib**（github.com/REAndroid/ARSCLib，Apache-2.0）
  + apksig（Apache-2.0）+ Bouncy Castle（MIT）：
  宽松许可地基，未来做重打包可原创实现。
- **Clone Profile 系**（CubClone 等，Apache-2.0，需
  Shizuku）：厂商双开底层，名额看 OEM（0–5），小米与
  系统双开同源易冲突，只适合可选增强。

**取舍**：v2.0 不做重打包（用户已选双开）。若以后要
3+ 账号，重打包是比虚拟容器更可控的 Phase-2 候选
（真实安装、通知真通道、targetSdk 不受限），代价是
签名类应用不可用；虚拟容器则胜在免安装多开但代价
全面更高。届时按目标应用类型二选一或并存分流：
微信/银行走工作资料，普通应用走重打包/虚拟。

## v2.0 架构

```
个人版（日常版）                     双开空间内部（带角标）
┌─────────────────────┐            ┌──────────────────────┐
│ MainActivity         │  bind     │ BridgeActivity        │
│  分身网格/添加/设置   │ ────────► │  拉起 WorkService     │
│ Channel              │ ◄──────── │  返回 Messenger binder │
│  Messenger 客户端     │  操作/结果 │ WorkService           │
│  超时/重连/兜底       │ ────────► │  list/clone/freeze/   │
└─────────────────────┘            │  uninstall/delete     │
        │ 打开分身                  └──────────────────────┘
        └──── LauncherApps.startMainActivity（系统通道）
```

- **主通道**：Messenger 服务绑定（Shelter 式 binder 传递的
  自研实现）。个人版用隐式 Intent 经系统转发拉起内部
  BridgeActivity，Bridge 把 WorkService 的 Messenger 经
  activity result 交回；之后操作带请求 id、12 秒超时、
  binder 死亡自动重连，结果真实回传（含冻结状态列表）。
- **认证**：首次连接生成随机配对密钥存入内部；之后每个
  操作必须带同一密钥。密钥冲突走重新配对（内部弹确认）。
  兜底单次操作密钥不对时内部弹确认框，防其他应用冒充。
- **兜底顺序**：Messenger → CrossProfileApps 直达
  BridgeActivity → 隐式 Intent 转发 → 打开内部版。
  列表/自检不走兜底，避免刷新时反复弹提示。
- **组件禁用技巧保留**：个人版禁用自己的 BridgeActivity，
  隐式请求只能落到内部那份，不弹选择框。组件状态按用户
  分别存储，CrossProfileApps 以内部用户为目标不受影响。
- **分身清单**：内部服务返回已双开/已冻结集合；系统默认
  带入的应用（设置/通讯录等）不冒充分身，用户主动双开
  的系统应用会记录。冻结分身在网格里有徽标，不再误显未双开。
- **克隆**：installExistingPackage（分包由系统处理）→
  enableSystemApp 兜底；已双开但冻结时直接解冻恢复。
- **诊断**：最近 100 条事件日志（通道尝试/结果/错误），
  设置 → 诊断与日志可查看/复制，通道自检一键 ping。
- **UI**：纯 framework 自绘（无 AndroidX/Gradle，手工
  aapt2+javac+d8 构建，62 KB）。底部导航、渐变页眉、
  分身网格、底部抽屉确认/菜单（永不用 AlertDialog
  setItems——小米会吞）、深色模式跟随系统、大字体可用。

## 已知限制

- 每应用 1 个分身（共 2 账号）；全机只能有一个工作空间。
- 分身数据不复制，需重新登录；少数应用（银行/支付）
  可能检测工作资料拒绝运行。
- 无真机验证：Messenger binder 经系统转发回传、HyperOS
  后台冻结内部服务、快捷方式添加等需用户实测，诊断日志
  已为此准备。

## v2.1 全面审计与优化（2026-12-29，谷歌/Pixel 系统为主）

用户系统变更为谷歌手机系统（Pixel/AOSP 风格），v2.1 做全面
审计（三路：通道/安全、UI/无障碍、Pixel/AOSP 特性），
不放弃 HyperOS 兼容。versionCode 11 / versionName 2.1，
同包名同密钥覆盖更新，保留空间与分身。

### 安全（P0 修复）
- 长期配对密钥永不进入隐式 Intent：兜底单次操作不带密钥，
  必须在双开空间内弹确认框才执行，且不自动配对/不借用已存密钥。
- bind 先做 HMAC 挑战应答，假 Bridge 伪造不出证明，
  个人版验过才发送操作；每请求带 nonce+HMAC，
  长期密钥只在首次配对、用户内部确认后经 Messenger 发送一次。
- 重新配对轮换新密钥，两边显示同一 6 位指纹码核对，
  旧配对立即失效；取消配对不断开现有通道。
- 冻结/解冻/取消只允许已记录分身，禁止冻结自身；
  桌面快捷方式带随机 token（存哈希校验），旧快捷方式失效需重加；
  取消双开/删除空间后禁用对应桌面快捷方式。
- Bridge 确认框限流、singleTop、配置变化不重复执行。

### 可靠性（P1 修复）
- 通道注册分项记录成功、失败重试（v2.0 部分失败永不重试）；
  首次配对超时 8s→30s，迟到结果作废不半接管；
  binder 死亡立即失败 pending，不再等满超时；
  操作去重 + deadline，过期破坏性操作丢弃。
- 取消系统卸载确认不再丢分身记录；记录集合同步+commit；
  种子化只认有桌面入口的非系统应用；批量冻结报失败数；
  删除空间文案改「正在删除」，失败写日志。
- 暂停工作应用（Pixel 抽屉工作标签页开关）有专门页面与恢复；
  findWorkUser 优先 CrossProfileApps 目标资料，
  避免误选私密空间/克隆资料；AdminReceiver 分步初始化。
- 异步回调判活、全局单抽屉、状态保存（页面/搜索）、
  深色/字体/旋转走 onConfigurationChanged 重建主题，
  修 BadToken 崩溃与窗口泄漏。

### UX/无障碍/性能
- 视图回收（网格/列表 ViewHolder）、网格自适应列数、
  应用列表 20 秒缓存、刷新不丢搜索焦点、加载补跑。
- TalkBack 描述（底栏/菜单/设置行/分身格）、触控目标 ≥48dp、
  对比度修正（warning/danger/accent 深色）、
  添加页加载/空/无结果状态、系统应用标识、结果计数、
  主页长按提示、通道失败横幅、配对冲突 24 小时降频。
- Pixel 适配：深色主题（values-night）、主题图标 monochrome 层、
  快捷方式自适应图标+蓝色角标、文案改「应用抽屉工作标签页」、
  诊断页显示系统版本/机型、日志可清空且分享前提醒含包名。
- targetSdk 保持 34：无前台服务、无边缘到边强制，
  Android 15/16 Pixel 上行为稳定；升 35 前需专项回归。

### 已知限制（未真机验证，Pixel 优先）
- Messenger binder 跨空间回传、HMAC bind 证明、
  CrossProfileApps consent 在 Pixel 上的真实表现未实测。
- WorkService 靠 started 保活（30 分钟空闲停），
  Pixel 后台限制下若被杀，靠 binder 死亡重连恢复。
- 旧桌面快捷方式因 token 校验失效，需重新添加。
- 首次配对仍需用户在内部确认框核对（防冒充靠角标+文案）。

## v2.2 双开超时修复（2026-12-29，用户实测 Muse 双开超时）

用户在谷歌/Pixel 系统上双开 Muse（com.facebook.aura，
Play 分包应用）45 秒后只看到「操作超时」。

根因分析（按可能性）：
1. `installExistingPackage` 是系统同步调用，大型/分包应用、
   Play 并发更新、资料刚解锁时可阻塞很久；v2.1 它跑在
   WorkService 唯一 HandlerThread 上，个人版 45 秒超时后
   回复即使迟到也被丢弃，且列表/状态查询全被堵在队列后。
2. 回复丢失/binder 死亡时个人版无从知道真实结果，
   只能裸报超时（可能其实已装上）。
3. 主方法返回 false/抛异常时无兜底（Shelter 对用户应用
   是复制 APK 安装，而非只靠 installExistingPackage）。

修复：
- 克隆独立后台线程异步执行，个人版立即 ack 后每 3 秒
  轮询 `clone_status`（180 秒），进度页显示已等待秒数、
  大型/分包提示、可「后台等待」；等待任务持久化，
  重开应用自动恢复查询；超时先查真实状态
  （已装上=成功/仍在进行=继续等/失败=真实原因）。
- 控制操作与克隆线程分离，克隆再慢也能查状态/列表；
  同应用去重、异应用 busy 提示；状态 running 残留
  超过 5 分钟且无活动任务判定中断可重试。
- `installExistingPackage` 60 秒看门狗；超时/失败/false
  转 PackageInstaller 兜底：读 base+split APK、逐个校验
  包名、整组 session 安装、状态接收器只认登记 session、
  需确认时拉起系统确认页继续等待。新增
  REQUEST_INSTALL_PACKAGES（资料所有者通常免确认，
  仍无 INTERNET）。
- 诊断：双开开始/方法/耗时/文件数大小全程日志并强制
  落盘，内部日志随状态回传个人版，失败页可复制日志，
  诊断页显示最近双开结果与等待中任务。
- 通道注册每进程只做一次，不再每个操作前调 DPM。

未真机验证：PackageInstaller 兜底在 Pixel 工作资料的
免确认表现、APK 文件可读性、Muse 分包实际耗时。

## v2.3 克隆挂起修复（2026-12-29，真机日志驱动）

用户日志（谷歌/Pixel 系统，空间当天 15:51 新建）：
v2.2 16:01:31 发起双开 Muse（com.facebook.aura，
73.6MB、2 个文件），16:02:01 受理 ack 超时（30s），
此后 clone_status 每约 15s 发起、每次 12s 超时，
16:02:03–16:05:42 无一应答，内部日志为空。
v2.1 同模式，且克隆后 list 也超时。

线程审计结论（v2.2「异步」名不副实）：
- WorkService 所有操作串行走唯一 HandlerThread；
  clone 虽提交后台执行器，但受理前在 handler 上调
  isInWorkProfile（DPM）、setupCrossProfileChannel（DPM）。
- clone_status/list/pair 在 handler 上调 labelFor /
  isInstalledHere / getInstalledApplications /
  isApplicationHidden 等 PM/DPM binder 调用。
- installExistingPackage 同步卡在系统包服务后，
  上述查询跟着堵，ack 与全部状态查询一起超时；
  内部日志又只能随状态回复回传，于是日志为空。

v2.3 修复：
- 非阻塞服务：Messenger handler 只解析+认证（prefs/HMAC）
  +受理应答，永不调 PM/DPM；身份缓存、清单/克隆状态
  内存快照、ping/clone_status/list 快照即时应答；
  克隆单线程执行器、控制操作独立线程池；通道注册与
  清单填充在服务启动后台完成。日志带线程名与 ack 延迟。
- 方法选择：分包（文件数>1）或 >30MB 跳过
  installExistingPackage，直走 PackageInstaller
  base+split 整组安装（包名逐个校验）；小应用直装
  看门狗 60s→20s 后转兜底。公开文档对直装耗时无保证，
  且其为同步不可取消调用；分包整组安装是成熟方案
  对用户应用的常规路径。
- 挂起收容：轮询退避 3→5→8→10s 且单飞；180s 后
  恢复引导（暂停再开启工作应用/重启手机），
  「重新检测」用 LauncherApps 独立核对角标分身；
  旧 pending 任务重开只显示恢复卡，不自动重发克隆。
- 内部日志可经 Bridge diag 模式拉取（HMAC 认证，
  只读 prefs/内存），Messenger 卡住时仍可达。
- 新建空间 10 分钟内确认页提示初始化可能更慢。

未真机验证：PackageInstaller 直达路径在 Pixel 工作
资料的免确认与 APK 可读性、ack 实际延迟、已挂起
服务经暂停/重启后的恢复表现。

## v2.4 前台双开架构（2026-12-29，真机日志驱动）

用户 v2.3 日志给出三个真根因（此前线程假设只对了一部分）：

1. **cached-app freezer 缓冲 Messenger**：16:22:40 pair/list
   ackMs=0（Bridge 刚跑过、内部进程未冻结）；用户 16:23:24
   确认双开，内部 16:24:23 才收到 op=clone
   （transitMs=59918），ackMs=23；clone_status 同样被缓冲
   （transitMs 50438→4431）后批量送达，进程再冻结后
   后续查询继续超时。结论：不能靠 Messenger 向缓存进程
   发起/轮询克隆。
2. **installExistingPackage 恒失败**：内部日志两次
   SecurityException "neither the device owner or affiliated
   user's profile owner"。该 API 要求资料与 device owner
   affiliated，普通工作资料不满足（Shelter 因此复制 APK
   安装用户应用）。v2.4 删除用户应用的直装路径，
   PackageInstaller 复制 APK 为主方法，系统应用保留
   enableSystemApp。诊断日志新增 isProfileOwner /
   affiliationIds / managedProfile。
3. **内部拿不到 APK 路径**：内部 PM 看不到只装在个人版的
   应用，v2.3 兜底 files=0。v2.4 由个人版随请求带入
   base+split 路径与 content URI（ApkProvider，
   grantUriPermissions，ClipData 授权），内部逐份记录
   canRead/长度，先试路径、读不到试 URI，落缓存校验
   包名后整组 session 安装。

v2.4 架构变更：
- 双开由个人版经 CrossProfileApps（兜底隐式转发，
  不 setPackage）拉起内部 BridgeActivity clone 模式：
  可见进度页（已等待秒数/后台等待）+ CloneService
  dataSync 前台服务保活执行安装 + 进度通知；成功页
  打开分身/完成，失败页原因/复制日志/重试。结果持久化，
  回日常版靠角标核对+列表刷新确认，不再 Messenger 轮询。
- Bridge 前台操作 HMAC 覆盖 op/pkg/nonce/发送时间/
  路径摘要，10 分钟时效 + nonce 防重放，长期密钥永不
  进入 Intent；未配对/验证失败只显示配对引导不执行。
- Messenger 保留给 list/status/ping/freeze 等：距上次
  应答 >8 秒先经 Bridge wake 模式唤醒内部进程再发送；
  只读操作超时唤醒后重试一次。卸载仍走前台确认。
- 新增权限 FOREGROUND_SERVICE、
  FOREGROUND_SERVICE_DATA_SYNC、POST_NOTIFICATIONS
  （通知拒绝不影响双开）；仍无 INTERNET。
  versionCode 14 / versionName 2.4，同包名同密钥覆盖。

未真机验证（风险排序）：CrossProfileApps 拉起 Bridge
并携带 extras/ClipData 授权的完整性；/data/app APK
跨资料可读性（日志逐份记录，URI 为第二来源）；
dataSync FGS 在工作资料的启动与通知表现；
PackageInstaller 在工作资料的免确认/确认页表现；
wake 唤醒后 Messenger 应答延迟。

## v2.5 删除空间修复（2026-12-29，用户报告驱动）

用户 v2.4 后报告「无法删除双开空间」（症状未明：超时/无响应/
报错皆有可能）。代码审计确认三处缺陷，与 v2.4 真机日志的
freezer 根因同源：

1. **删除走 Messenger**：设置页两次确认后经 Channel 发
   op=delete_space（45s 超时）给内部 WorkService。内部进程
   被 cached-app freezer 冻结时消息被缓冲近一分钟
   （v2.4 日志 transitMs=59918），且 WorkService 对破坏性
   操作有 deadline 检查，缓冲送达时可能已被判过期丢弃。
2. **wipe 异常被吞**：Helper.deleteSpace 在延迟线程里调
   wipeData(0) 后立即返回 ok，异常只写内部日志——资料真删
   时日志随资料消失，删失败时用户也看不到原因。
3. **删后无状态清理**：个人版不检测空间消失，分身记录/
   pending/快捷方式 token/配对密钥残留，重建后状态错乱。

审计排除项：device_admin.xml 已声明 <wipe-data/> 策略
（USES_POLICY_WIPE_DATA）；全仓无 addUserRestriction 调用，
我们从未设置 DISALLOW_REMOVE_MANAGED_PROFILE 等限制。

v2.5 修复：
- 删除改走前台 BridgeActivity delete 模式（同 v2.4 双开）：
  CrossProfileApps 直达/隐式转发，HMAC 认证（长期密钥不进
  Intent，nonce 防重放），内部可见确认页 + 进度页；
  旧兜底单次操作 delete 与内部版设置行也汇入同一流程。
- Helper.deleteSpace 同步执行：护栏（资料所有者且非主用户，
  主用户绝不 wipe 防恢复出厂）→ 记录 isProfileOwner/
  affiliation/managed 诊断 → 防御性解除
  DISALLOW_REMOVE_MANAGED_PROFILE → 依次
  wipeData(WIPE_SILENTLY, reason) → wipeData(0, reason) →
  wipeData(0)（现行签名 API 28+，minSdk 28 直调），
  全部失败把确切异常返回 UI。
- 失败 UI：重试删除 / 打开系统设置（ACTION_SYNC_SETTINGS
  账号页，退回设置首页；无公开直达移除 Intent，不假装有）
  / 复制日志；文案给出 Pixel 路径（设置 → 密码、密钥与
  账号 → 工作 → 移除工作资料）与 HyperOS 搜索引导。
  日常版打不开删除页时同样弹系统设置兜底。
- 删后检测：个人版记录 had_space/pending_delete，refresh
  发现空间消失（暂停不误判）→ 清分身/pending/快捷方式
  token、禁用桌面快捷方式、轮换配对密钥（重建走首次
  配对确认）→ 弹「双开空间已删除」可一键重新创建向导。
- 变更操作 freezer 审计：卸载已走前台确认；冻结/解冻
  （含全部）幂等，Messenger 超时改唤醒后重试一次；
  list/status/ping 已有唤醒+重试；transitMs 继续记录。

未真机验证（风险排序）：wipeData(WIPE_SILENTLY, reason)
在该机是否被接受（已做三级降级）；CrossProfileApps 拉起
delete 页的完整性；删后检测在移除动画期间的时序
（findWorkUser 残留/暂停误判）；重建后首次配对流程。
versionCode 15 / versionName 2.5，同包名同密钥覆盖，
权限不变（7 个，无 INTERNET）。


## v2.6 配对恢复修复（2026-12-29，用户报告驱动）

用户此前直接卸载日常版（双开空间未关），重装新版后截图
显示「通道还没连上」+「通道需要重新配对」抽屉；随后报告
「就是配不上对呀，他就一直跳一直跳，而且就还死机了」。

代码审计确认的循环/冻结成因：

1. **抽屉循环**：`showPairConflict` 的确认与取消两个动作都把
   `pairConflictShown` 复位为 false，24 小时节流只在取消时
   写时间戳。点「重新配对」后只要失败/取消，回到日常版
   onResume/onActivityResult 刷新 → list 再报 pair_conflict
   → 抽屉立即重弹；Channel 旧确认抽屉与内部确认页叠加，
   用户感知为「一直跳」。
2. **反复拉起内部页**：配对冲突时每次 refresh 都走
   ensureConnected 用隐式 Intent 拉起内部 BridgeActivity
   做 bind，bind 证明必然失败（日常版重装后密钥已换、
   内部仍是旧密钥），页面来回跳；onCreate+onResume+
   onActivityResult 连环刷新无合并。
3. **主线程降载不足**：refreshState 在主线程调
   findWorkUser/pausedWorkUser（LauncherApps binder），
   配对失败时 applyLauncherFallback 在主线程逐应用查
   LauncherApps，每次刷新全跑一遍，界面卡顿/假死。
4. **安全缺陷**：旧 sendPairReset 把新配对密钥明文放进
   隐式 Intent 的 EXTRA_SECRET，违背 v2.1「密钥不进
   隐式 Intent」原则（其他应用可能拦截）。

v2.6 修复：

- **提示只弹一次**：配对冲突抽屉每会话最多一次，确认/取消
  都不复位 shown（成功连上才复位）；取消写 24 小时节流；
  后续入口是主页静态恢复卡，不再靠弹窗循环。
- **冲突缓存+刷新合并**：pair_conflict 结果缓存 5 分钟，
  期间刷新直接回缓存、不拉起内部页；用户点重新配对/
  打开内部版/横幅重试时清除缓存真连接。refreshState
  600ms 内合并；findWorkUser/pausedWorkUser 3 秒缓存；
  LauncherApps 降级清单改后台线程。
- **重新配对状态机**：单飞（进行中重复发起忽略并日志）、
  失败冷却退避 5/15/60 秒、尝试/失败次数与最近原因
  持久化；进行中刷新等连接请求合并等待，不另行拉起
  Bridge。取消真正停止，不自动重试。
- **密钥轮换新流程**：日常版生成新密钥，Intent 只带
  6 位指纹+nonce 到内部确认页；用户确认后内部只记录
  待轮换指纹（5 分钟有效）并把 WorkService binder 交回；
  日常版经 Messenger 送新密钥（HMAC 证明持有），内部
  核对指纹一致才落盘替换旧密钥，消费即清防重放；
  日常版随后验证 list 通了才报成功。binder 丢失时
  bind 模式可凭待轮换指纹恢复送达。
- **逃生通道**：主页恢复卡含重新配对 / 打开内部版重置
  配对 / 复制日志；失败 ≥2 次额外显示系统设置移除
  工作资料兜底（深链账号页 + Pixel/HyperOS 路径文案，
  明示删分身警告）。内部版新增「重置配对」清旧密钥，
  回日常版走首次配对确认。
- **诊断**：诊断页显示配对状态/尝试/失败/冷却/最近原因；
  日志 reason=key_mismatch/bind_timeout/confirm_cancelled，
  含 attempt/failures/cooldownMs 与既有 transitMs。

未真机验证（风险排序）：内部确认后 binder 经
startActivityForResult 跨资料回传的完整性（与 bind 模式
同一机制，日志记 binder=true/false）；Messenger 送密钥
时内部进程冻结缓冲（确认页刚在前台，进程应未冻结，
pair 操作 12 秒超时）；恢复卡在分身非空时的布局；
内部重置后首次配对确认页的出现时机。
versionCode 16 / versionName 2.6，同包名同密钥覆盖，
权限不变（7 个，无 INTERNET）。

## v2.7 应用内删除空间修复（2026-12-29，用户报告驱动）

用户 v2.6（通道正常、无分身、工作应用时有暂停）报告应用内
删除不管用，系统设置里找不到移除入口（「工作资料设置」页只有
暂停开关，搜索「移除工作资料」无精确结果），要求从软件内删掉
空间、恢复无「个人 / 工作」标签后再卸载应用。

删除全链路审计发现的失效模式：
1. **暂停时删除入口够不着 + 无预检**：暂停（quiet mode）时
   MainActivity 渲染被暂停页覆盖，设置页删除行点不到；
   confirmDeleteSpace/launchDeleteBridge 也不查暂停，内部
   Activity 在 quiet mode 拉不起来，只表现为没反应。
2. **配对不一致堵死删除**：BridgeActivity.handleDeleteRequest
   认证失败只弹配对引导（showCloneAuthFailure）不执行；
   卸载重装日常版后配对对不上时空间删不掉。
3. **拉起失败无兜底**：launchDeleteBridge 直达+隐式都失败
   只报 delete_launch_failed，没有 Messenger 兜底；
   tryDirectBridge 多数失败原因静默不记日志。
4. **wipe 顺序与异常汇总**：WIPE_SILENTLY 在前（Android 10
   为工作资料加的静默标志，非 device-owner 专属，但个别
   系统可能拒绝）；全部失败只报最后一个异常。
5. **系统入口文案过时**：「密码、密钥与账号 → 工作」与
   Pixel 实际路径不符，移除在「密码、通行密钥和账号」页
   顶部；「工作资料设置」页只有暂停开关、没有移除。

v2.7 修复：
- 删除前新鲜暂停检测（pausedWorkUserFresh 绕缓存）：
  日常版确认前 + Channel 发起前双查；暂停时弹卡片说明，
  「开启工作应用并继续删除」一键解除暂停后自动继续；
  暂停页新增删除入口。内部删除页不受影响（能打开即未暂停）。
- 删除认证失败改走内部双重确认：用户本人在双开空间里
  两次点确认才 wipe，隐式 Intent 永不静默触发；日志记
  认证失败原因码。非删除操作 HMAC 安全不变。
- 拉起顺序：暂停预检 → 前台删除页（直达/隐式）→
  Messenger 兜底（唤醒后发 op=delete_space，WorkService
  同步 wipe）；直达失败原因全日志。失败页加「重试删除」。
- wipeData 顺序改 0,reason → WIPE_SILENTLY,reason →
  wipeData(0)，每步异常类名+信息汇总上屏+日志；护栏
  不变（资料所有者且非主用户才 wipe，device_admin.xml
  已声明 wipe-data 策略）。
- 系统兜底文案改 Pixel 正确路径（设置 → 密码、通行密钥
  和账号 → 顶部「移除工作资料」→ 删除）；按钮仍开
  ACTION_SYNC_SETTINGS 账号页（无公开直达移除 Intent）。
- 删除 UX：状态检查日志（分身数/暂停/配对冲突）、内部
  进度页已等待秒数、日常版删后轮询检测（3 秒×20）→
  「已删除」提示含卸载应用恢复原样指引；每步日常版
  日志可复制（内部进程消失也不丢）。

未真机验证（风险排序）：wipeData(0, reason) 在该机是否
被接受（已三级降级+异常汇总）；requestQuietModeEnabled
解除暂停后内部页拉起时序（1.5 秒后重试，仍暂停会再弹
卡片）；Messenger 兜底删除时内部进程冻结缓冲。
versionCode 17 / versionName 2.7，同包名同密钥覆盖，
权限不变（7 个，无 INTERNET）。

## v2.8 分包校验修复（2026-12-29，真机日志驱动）

空间重建、配对正常后双开磁力搜索神器
(com.iwannasee.magnetbee，14.4MB，splits=4，sdk=35）：
Bridge 双开已认证、CloneService FGS 已启动、base 与
split_config.arm64_v8a.apk 均 canRead=true，随后
安装包名校验失败[1] archive=null，44ms 中止，两次相同。

根因：PackageManager.getPackageArchiveInfo() 对配置
分包返回 null，v2.4 起的逐文件严格校验把合法分包误杀，
PackageInstaller session 从未真正提交。

修复：base 严格校验 archive 包名 == 目标包；分包
archive 非空时包名必须一致（不一致中止），archive 为
null 时要求与 base 同一 /data/app/<pkg>-.../ 目录且
文件名为 split_*.apk 才接受（日志「校验[split] archive=null
按同目录分包接受」），分包签名/包名一致性交
PackageInstaller session 系统校验。路径来自个人版
ApplicationInfo sourceDir/splitSourceDirs 且 HMAC 覆盖；
URI 兜底从 URI path 参数取同一同目录证据，规则一致。
每份文件校验决策全日志。

同日志：直达失败 cpa=true canInteract=false（跨资料
交互未授权，隐式转发正常）。v2.8 记住未授权状态 60 秒
直接走隐式转发、只记一次日志；设置/帮助已有授权入口
（needsConsent/requestConsent，授权后清缓存）。
setCrossProfilePackages 注册正确，未授权是用户同意
状态而非注册问题，双开不依赖直达。

未真机验证：PackageInstaller session 对该应用分包组
的系统校验与确认弹窗表现（状态码日志可定位）；
Muse 分包同理。versionCode 18 / versionName 2.8，
同包名同密钥覆盖，权限不变（7 个，无 INTERNET）。


## v2.9 安装确认流程修复（2026-12-29，真机日志驱动）

Muse 双开校验通过（base archive 正常、split 按同目录接受），
PackageInstaller 提交 session，canRequestInstalls=false，
status=-1 STATUS_PENDING_USER_ACTION，旧版广播接收器后台
startActivity 拉确认页后 150 秒超时、finished=false。
未知用户是没看到确认页还是没点；Android 15 后台启动限制
可能静默拦截广播上下文的 startActivity，日志「已拉起」
不等于页面真的出现。且旧版超时后 abandonSession，迟到
确认也救不回来。

修复：
- 预检：Bridge 双开前查 canRequestPackageInstalls（系统
  应用跳过），未授权显示引导页：去允许（ACTION_MANAGE_
  UNKNOWN_APP_SOURCES 本包，工作资料内打开，兜底应用
  信息页）→ 回来 onResume 复查并显示状态 → 我已允许，
  继续双开；另有不授权走系统确认页的逃生按钮。个人版
  确认抽屉加首次授权预提示。
- 确认页拉起：InstallStatusReceiver 不再后台 startActivity，
  保存确认 Intent + confirmSince，发高优先级通知兜底
  （点通知打开确认页）；前台 BridgeActivity 进度页轮询
  到确认 Intent 后自动拉起一次，显示等待系统确认秒数，
  「重新打开确认页」可手动再拉；取消等待只关页面，
  FGS 后台继续。
- 等待与对账：安装等待 150→300 秒，每 5 秒 latch 轮询
  + isInstalledHere 收敛成功；超时不 abandonSession、
  不清持久化待确认安装（pkg/label/session/start/
  confirmSince），迟到 STATUS_SUCCESS 经接收器或
  listWorkApps/Bridge 轮询 reconcile 对账记分身落 done。
- 日志：canRequestInstalls 预检/授权后复查、确认 Intent
  到达/前台拉起结果/手动重拉、状态码+名称、confirmWaitMs、
  轮询命中、迟到对账。

未真机验证（风险排序）：未知来源设置页在工作资料内打开
的是否为内部这份的开关；授权后 session 是否免确认直接
成功；确认 Intent 前台拉起在该机表现；通知兜底点击
打开确认页。versionCode 19 / versionName 2.9，同包名
同密钥覆盖，权限不变（7 个，无 INTERNET）。

## v3.0 工作政策安装限制修复（2026-12-29，真机截图驱动）

v2.9 引导用户去系统「安装未知应用」页授权，用户截图显示
带角标双开空间的开关「已被工作政策禁用 / 请与您的 IT
管理员联系」——受管理资料里 DISALLOW_INSTALL_UNKNOWN_
SOURCES 被置位，开关点不了。IT 管理员就是我们自己（资料
所有者 isProfileOwner=true 已由日志证实），v2.9 把用户送到
死开关是流程缺陷。

限制归属（AOSP UserManager 文档查证）：
- DISALLOW_INSTALL_UNKNOWN_SOURCES：资料所有者可设置/
  清除，作用于本资料；置位时用户不能改未知来源开关。
- DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY：设备级变体，
  资料所有者也可启用（影响所有资料）；若由设备所有者
  设置，资料所有者清除可能无效/抛 SecurityException。
- DISALLOW_INSTALL_APPS：对受管理资料本无效果，但会阻止
  资料所有者装应用；置位时一并清除（只清自己资料）。
清除限制只让开关可点，canRequestPackageInstalls 仍需用户
打开开关（或走系统确认页），日志分开记录 before/after。

修复：
- Helper.ensureInstallPolicy(reason, force)：查
  hasUserRestriction 三项 + dpm.getUserRestrictions(admin)
  + canRequestInstalls，逐项 clearUserRestriction（异常
  容错记类名+信息），复查并缓存/落盘摘要（60 秒节流，
  force 绕过）。只在资料所有者身份下执行，后台线程调用。
- 调用点：AdminReceiver 创建完成/onEnabled（新资料）、
  setupCrossProfileChannel（已有资料迁移：日常版打开/
  wake/bind 拉起内部进程即触发，覆盖更新后打开一次即可，
  不用重建空间）、Bridge 双开预检（异步，进度页先显示
  「正在检查安装政策」）、clonePackage 开始（Messenger
  路径兜底）。
- 引导页政策感知：限制已解除→正常「去允许」主按钮；
  仍锁死→主按钮改「走系统确认页继续双开」（前台拉起
  确认页，v2.9 路径），去允许降为次要入口，文案明说
  已尝试解除没成功、开关点不了。
- 诊断：诊断页显示安装政策摘要（内部版本地缓存，日常版
  经通道自检 ping 回传 KEY_INSTALL_POLICY，ping 不发
  DPM 调用）；日志含 before/after 限制、清除项、异常、
  canRequestInstalls 前后值。

验证：干净构建（9 个既有弃用警告），apksigner 证书
942f2739…3e85 与 v2.9 一致，aapt2 versionCode 20 /
3.0、minSdk 28、targetSdk 34、7 权限无 INTERNET，
dex 含 v3.0/安装政策文案，项目与 your_files 副本 SHA
一致。未真机验证（风险排序）：该机限制究竟由谁置位、
资料所有者清除是否被接受（若为设备所有者全局限制则
清除无效，此时引导页走系统确认页兜底）；解除后开关
打开后 session 是否免确认；已有资料迁移触发时序。

## v3.1 全面审计与完善（2026-12-29，用户确认双开成功后）

里程碑：用户在谷歌/Pixel Android 15 上确认「应用双开
成功了，基本可以了」（v3.0）。v3.1 不改已验证双开主流程
（前台 Bridge 克隆、PackageInstaller APK 复制、split
校验、安装政策解除、确认流程、配对、删除），只做审计
守卫与用户新需求。versionCode 21 / versionName 3.1，
同包名同密钥覆盖，7 权限无 INTERNET。

### 用户需求落地
- **一处关闭/删除/卸载**：现实是卸载个人版不能自动删
  工作资料（资料所有者副本还在）。设置页危险区收齐
  「关闭并删除双开空间」+「卸载本应用」并讲清顺序，
  空间还在时点卸载先拦截引导先删空间；删后成功页
  一键「卸载双开空间（恢复原样）」/重新创建/先留着；
  向导页（空间已删/未创建）常驻卸载+帮助入口，弹窗
  关掉后入口不消失。新增「暂停双开空间（保留数据）」
  行（quiet mode），「暂停全部分身」改名「冻结全部分身」
  统一术语；帮助新增暂停/冻结/删除区别、直接卸载说明。
- **分身截图分享**：无 API 能让个人相册直接看到工作
  截图。策略层注册 ACTION_SEND/SEND_MULTIPLE image/*
  跨资料过滤器（仅工作→个人方向
  FLAG_PARENT_CAN_ACCESS_MANAGED；个人→工作系统默认
  已有，不显式扩大），channel_setup_v 升 4 老用户升级
  打开一次即激活；解除 DISALLOW_SHARE_INTO_MANAGED_
  PROFILE / DISALLOW_CROSS_PROFILE_COPY_PASTE（防御性，
  我们从未设置）。个人版新增 ShareReceiverActivity
  「保存到日常相册」：分享面板选它即落入个人
  MediaStore Pictures/双开空间（API 29+ 免权限，
  IS_PENDING 写入、50MB 上限、MIME 校验、文件名净化）；
  组件状态个人启用/内部禁用防双入口。内部版新增
  「把截图发到个人版」选图（可多选）分享，设置/帮助
  有入口与说明。只用户主动分享才出空间，不自动同步
  （防云备份外泄），不做 DocumentsProvider/File Shuttle。

### 审计修复（P0/P1）
- P0 配对发送失败死锁：pairStep allowReconnect 改
  false，binder 配对瞬间死亡不再楔死 Channel。
- P0 Bridge singleTop 吞新请求：onNewIntent 全 mode
  分发（wake 处理，bind/diag/pair_reset/op 忙碌明确
  记录），pairReset 加 60s、diag 加 15s 超时兜底。
- P0 克隆门闩统一：Helper AtomicReference 门闩覆盖
  CloneService/Bridge fallback/Messenger 旧路径，
  并发克隆同一/不同包返回 clone_busy 不写状态。
- P1 重复变更操作回调保证一次（op_in_flight 结果码）；
  取消重新配对不误伤原有可用通道；旧 binder 死亡
  身份守卫不误杀新连接；clone_status 判中断同时查
  CloneService；CloneService 收尾 finally 化、最终
  通知可划掉、Error 也清 activePkg。
- P1 诊断闭环：诊断页复制改含内部日志，清空同步清
  内部日志缓存，隐私提示改含应用名称与包名。
- P1 日志刷屏：list/clone_status/ping 正常收发不逐条
  记（只记 ≥1s 高延迟/失败/超时），连续相同事件合并
  计数，缓冲 100→200 条，刷新合并不再记日志。
- P1 无障碍/对比度：导航选中态 setSelected + 标签子
  控件退出无障碍树，选中/返回文字改 accentText
  （深色 3.55:1→8.48:1），按钮/行增加 focused 描边
  与 disabled 态，内部版删除行补焦点与描述。

### P2 清单（未做，排期）
- bind 迟到结果 generation/nonce 对应校验；bind 类
  失败短冷却防刷新拉起 Bridge；控制操作单线程化 +
  执行前 deadline 复查；list 刷新单飞+世代号；
  Bridge 政策检查期间离开页面克隆静默取消；主线程
  binder 节流（syncBridge 缓存、轮询对账移后台）；
  wake 节流合并；暂存文件失败清理；InstallStatus
  expectation 泄漏；paused 判定只认自家资料；
  网格/内部行可见 ⋮ 按钮；抽屉标题语义与滚动位置
  保持；进度秒数播报节流；主题 windowBackground/
  系统栏颜色；添加页包名小字；文案 i18n 化。
  Messenger OP_CLONE 旧链路保留兼容并已纳入统一
  门闩，后续可标注 legacy 或下线。

### 回归清单（真机失败 → 现行守卫）
| 历史失败 | 守卫（勿回退） |
|---|---|
| installExistingPackage affiliated 恒失败 | 用户应用只走 PackageInstaller APK 复制，系统应用 enableSystemApp |
| cached-app freezer 缓冲 Messenger 约 60s | 双开/删除/卸载走前台 Bridge 页+FGS；Messenger 操作前 wake+超时唤醒重试；handler 非阻塞快照应答 |
| 内部 PM 看不到个人应用 files=0 | 个人版带入 base+split 路径/URI，内部逐份 canRead 日志 |
| split 分包 archive=null 被误杀 | base 严校验，分包同目录 split_* 接受，系统 session 终验 |
| 未知来源开关被工作政策禁用 | PO 主动 clearUserRestriction 解除安装限制，引导页政策感知 |
| 系统确认页后台拉起被拦/超时放弃 | 前台进度页拉起+通知兜底，300s 等待，超时不放弃 session，迟到成功对账 |
| 配对循环一直跳/死机 | 提示每会话一次、冲突缓存 5 分钟、刷新合并、单飞+冷却、恢复卡 |
| 删除不管用（暂停/配对不一致/异常被吞） | 暂停预检一键开启、内部双重确认、wipe 同步异常上屏、Messenger 兜底、删后检测清理 |
| 克隆状态被堵/裸超时 | 异步 ack+轮询退避单飞、超时查真实状态、内部日志 Bridge 拉取 |
| AlertDialog 菜单被小米吞 | 全自绘抽屉菜单，永不用 setItems |

未真机验证（风险排序）：跨资料 SEND 过滤器在该机分享
面板是否出现个人标签/个人 Muse/保存到日常相册；
ShareReceiver 落盘后个人相册与 Muse 选择器可见性；
HyperOS 分享面板是否呈现跨资料入口；暂停空间行
requestQuietModeEnabled(true) 表现；统一克隆门闩与
配对超时守卫的真机时序。

## v3.2 取消双开/卸载分身修复（2026-12-29，用户报告驱动）

用户报告：「在双开空间无法直接取消双开卸载双开应用」
（双开已成功，症状细节未知）。

### 根因候选（代码审计确认的失效模式）
1. 个人版取消双开走无认证兜底通道：内部弹「未通过配对
   验证」确认框（标题还是包名）→ 后台线程
   startActivity(ACTION_DELETE) → 立即 toast+finish 报 ok。
   确认页可能被工作政策/后台启动限制拦下，用户取消也
   无结果核实，记录靠下次列表顺手清理。
2. 卸载类工作政策限制从未解除：DISALLOW_UNINSTALL_APPS /
   DISALLOW_APPS_CONTROL 置位时卸载入口被禁用（与 v3.0
   安装限制同源，PO 应自清）。
3. 单应用 uninstall-blocked 与冻结（隐藏）状态未处理：
   管理员装入/标记或隐藏分身的系统卸载可能被拒。
4. 内部版主线程直接 uninstallClone 后立刻 refresh，
   记录未清、界面像没删掉。

### 修复
- 前台取消双开页（MODE_UNINSTALL，同双开/删除）：个人版
  HMAC 认证直达进度页，配对不一致内部双重确认；暂停
  预检一键开启；拉起失败转 Messenger 唤醒兜底。
- Helper.ensureUninstallPolicy：PO 清除
  DISALLOW_UNINSTALL_APPS / DISALLOW_APPS_CONTROL，
  channel_setup 迁移 + 每次卸载预检，before/cleared/
  stillBlocked/errors 全日志。
- 预检解除 dpm.setUninstallBlocked(pkg,false) 并记录
  isUninstallBlocked 前后；冻结分身先解冻再卸载。
- PackageInstaller.uninstall + UninstallStatusReceiver
  （不导出、只认登记/持久化包名）：待确认 Intent 由
  前台进度页拉起（可重新打开），状态码+名称日志；
  ACTION_DELETE 仅作提交失败兜底。
- 待核实状态落盘（running/done/failed），进度页轮询
  对账：分身消失才清记录+报成功，5 分钟未核实不假报
  成功、不清记录，迟到成功下次列表刷新对账；失败页
  重试/打开系统设置（应用信息）/复制日志。
- 桌面快捷方式只在核实卸载完成后禁用（旧版提交即禁用，
  用户取消确认也会失效）。
- 内部版长按取消双开改走同一前台页（storedSecret 签名）。
- 冻结/解冻路径未改（Messenger+wake+超时重试），与
  卸载共用 op 审计无回退。

### 验证
干净构建、apksigner 同证书、aapt2 v3.2、grep 审计
（见交付报告）。未真机验证（风险排序）：PackageInstaller
卸载在该机是否弹系统确认/免确认直接成功；卸载限制
实际由谁置位、PO 清除是否被接受；uninstall-blocked
实际状态；HyperOS 卸载确认页表现。
