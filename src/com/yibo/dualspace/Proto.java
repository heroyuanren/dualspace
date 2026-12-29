package com.yibo.dualspace;

/**
 * 个人版 ↔ 双开空间内部的通信协议（v2.0）。
 *
 * 主通道：Messenger 服务绑定。个人版用隐式 Intent（ACTION_BRIDGE,
 * mode=bind）经系统跨空间转发拉起双开空间里的 BridgeActivity，
 * Bridge 把 WorkService 的 Messenger binder 通过 activity result
 * 交回来；之后所有操作走 Messenger，带请求 id、超时与结果回调，
 * 个人版能拿到真实的成功/失败和分身列表（含冻结状态）。
 *
 * 兜底通道（依次尝试）：CrossProfileApps 直达 BridgeActivity
 * 执行单次操作（无结果回调，靠回到前台时刷新）；打开带角标的
 * 内部版让用户在里面操作。
 *
 * 认证（v2.1）：首次连接时个人版生成随机配对密钥，用户在
 * 双开空间内确认后经 Messenger 存入；之后 bind 先做 HMAC
 * 挑战应答（假 Bridge 拿不到密钥），每个操作带 nonce+HMAC，
 * 长期密钥永不进入隐式 Intent。兜底单次操作不带任何密钥，
 * 必须在双开空间内弹确认框后才执行。重新配对轮换新密钥，
 * 两边显示同一指纹码供用户核对。
 */
final class Proto {
    private Proto() {
    }

    static final String ACTION_BRIDGE = "com.yibo.dualspace.action.BRIDGE";
    /** v1.x 的旧 action，保留注册以兼容旧版发出的请求。 */
    static final String ACTION_CLONE_LEGACY = "com.yibo.dualspace.action.CLONE";

    static final String EXTRA_MODE = "mode";
    static final String MODE_BIND = "bind";
    static final String MODE_OP = "op";
    static final String MODE_PAIR_RESET = "pair_reset";
    /** v2.3: 只读诊断（内部日志+克隆状态），HMAC 认证，不碰 PM/DPM。 */
    static final String MODE_DIAG = "diag";
    /** v2.4: 在双开空间前台执行双开（可见进度+FGS），不走 Messenger。 */
    static final String MODE_CLONE = "clone";
    /** v2.4: 只看当前/最近双开进度（通知点击入口）。 */
    static final String MODE_CLONE_UI = "clone_ui";
    /** v2.4: 唤醒内部进程（防 cached-app freezer 缓冲 Messenger）。 */
    static final String MODE_WAKE = "wake";
    /** v2.5: 在双开空间前台确认并删除整个空间，不走 Messenger。 */
    static final String MODE_DELETE_SPACE = "delete_space_ui";
    /** v3.2: 在双开空间前台取消双开（系统卸载确认+进度核实）。 */
    static final String MODE_UNINSTALL = "uninstall_ui";

    static final String EXTRA_OP = "op";
    static final String EXTRA_PACKAGE = "package";
    static final String EXTRA_SECRET = "secret";
    static final String EXTRA_REQ_ID = "req_id";
    static final String EXTRA_MESSENGER = "messenger";
    /** v2.1 认证：每请求随机 nonce + HMAC，长期密钥不再随请求发送。 */
    static final String EXTRA_NONCE = "nonce";
    static final String EXTRA_AUTH = "auth";
    static final String EXTRA_BIND_NONCE = "bind_nonce";
    static final String EXTRA_BIND_PROOF = "bind_proof";
    static final String EXTRA_SHORTCUT_TOKEN = "shortcut_token";
    static final String EXTRA_DEADLINE = "deadline_ms";
    /** v2.3: 个人版随 clone 请求带的应用信息，内部受理时无需查 PM。 */
    static final String EXTRA_LABEL = "label";
    static final String EXTRA_SIZE_MB = "size_mb";
    static final String EXTRA_FILE_COUNT = "file_count";
    static final String EXTRA_SENT_AT = "sent_at_ms";
    /** v2.4: 个人版随双开请求带入的 APK 路径/URI（内部 PM 看不到个人版应用）。 */
    static final String EXTRA_APK_PATHS = "apk_paths";
    static final String EXTRA_APK_URIS = "apk_uris";
    static final String EXTRA_SYSTEM_APP = "system_app";
    /** v2.6 重新配对：Intent 只带指纹+nonce，新密钥确认后经 Messenger 送。 */
    static final String EXTRA_PAIR_FINGERPRINT = "pair_fingerprint";

    static final String OP_PAIR = "pair";
    static final String OP_PING = "ping";
    static final String OP_LIST = "list";
    static final String OP_CLONE = "clone";
    /** v2.2: 查询异步双开进度（克隆在内部后台执行，个人版轮询）。 */
    static final String OP_CLONE_STATUS = "clone_status";
    static final String OP_FREEZE = "freeze";
    static final String OP_UNFREEZE = "unfreeze";
    static final String OP_FREEZE_ALL = "freeze_all";
    static final String OP_UNFREEZE_ALL = "unfreeze_all";
    static final String OP_UNINSTALL = "uninstall";
    static final String OP_DELETE_SPACE = "delete_space";

    static final String KEY_OK = "ok";
    static final String KEY_MESSAGE = "message";
    static final String KEY_CODE = "code";
    static final String KEY_CLONED = "cloned_pkgs";
    static final String KEY_FROZEN = "frozen_pkgs";
    static final String KEY_RECORDED = "recorded_pkgs";
    static final String KEY_CLONE_STATE = "clone_state";
    static final String KEY_CLONE_METHOD = "clone_method";
    static final String KEY_CLONE_ELAPSED_MS = "clone_elapsed_ms";
    static final String KEY_WORK_LOG = "work_log_tail";
    static final String KEY_ACK_LATENCY_MS = "ack_latency_ms";
    static final String KEY_CLONE_THREAD = "clone_thread";
    static final String KEY_ACTIVE_CLONE = "active_clone_pkg";
    static final String KEY_PROFILE_CREATED_AT = "profile_created_at";
    static final String KEY_AFFILIATION = "affiliation_diag";
    // v3.0 安装政策诊断（内部版缓存回传，ping 不发 DPM 调用）。
    static final String KEY_INSTALL_POLICY = "install_policy_diag";

    static final String CODE_OK = "ok";
    static final String CODE_UNPAIRED = "unpaired";
    static final String CODE_PAIR_CONFLICT = "pair_conflict";
    static final String CODE_AUTH = "auth_failed";
    static final String CODE_NOT_WORK = "not_work_profile";
    static final String CODE_FAILED = "failed";
    static final String CODE_CLONE_STARTED = "clone_started";
    static final String CODE_CLONE_RUNNING = "clone_running";
    static final String CODE_CLONE_DONE = "clone_done";
    static final String CODE_CLONE_BUSY = "clone_busy";

    static final int MSG_REQUEST = 1;
    static final int MSG_RESPONSE = 2;

    static final String PREFS = "dualspace";
    static final String PREF_SECRET = "pair_secret";
    static final String PREF_RECORDED_CLONES = "recorded_clones";
    static final String PREF_DIAG_LOG = "diag_log";
    static final String PREF_WIZARD_DONE = "wizard_done";
    // v2.2 异步双开状态（内部记录真实进度，个人版记录等待中的任务）
    static final String PREF_WORK_CLONE_PKG = "work_clone_pkg";
    static final String PREF_WORK_CLONE_STATE = "work_clone_state";
    static final String PREF_WORK_CLONE_MSG = "work_clone_msg";
    static final String PREF_WORK_CLONE_METHOD = "work_clone_method";
    static final String PREF_WORK_CLONE_START = "work_clone_start";
    static final String PREF_WORK_CLONE_FINISH = "work_clone_finish";
    static final String PREF_PENDING_CLONE_PKG = "pending_clone_pkg";
    static final String PREF_PENDING_CLONE_LABEL = "pending_clone_label";
    static final String PREF_PENDING_CLONE_START = "pending_clone_start";
    static final String PREF_LAST_CLONE = "last_clone_outcome";
    static final String PREF_LAST_WORK_LOG = "last_work_log";
    static final String PREF_PROFILE_CREATED_AT = "profile_created_at";
    static final String PREF_PENDING_CLONE_ATTEMPTS = "pending_clone_attempts";
    // v2.5 删除空间：个人版记录曾有空间/已发起删除，删后清理状态。
    static final String PREF_HAD_SPACE = "had_space";
    static final String PREF_PENDING_DELETE_AT = "pending_delete_at";
    static final String PREF_LAST_DELETE = "last_delete_outcome";
    // v2.6 配对恢复状态机（个人版）：尝试次数/原因/冷却/提示节流。
    static final String PREF_PAIR_ATTEMPTS = "pair_attempts";
    static final String PREF_PAIR_FAILURES = "pair_failures";
    static final String PREF_PAIR_LAST_REASON = "pair_last_reason";
    static final String PREF_PAIR_COOLDOWN_UNTIL = "pair_cooldown_until";
    static final String PREF_PAIR_CONFLICT_AT = "pair_conflict_at";
    // v2.6 待确认的配对轮换（内部版）：指纹+nonce+过期时间，
    // 用户在内部页确认后才写入，Messenger 送达新密钥时核对消费。
    static final String PREF_PENDING_PAIR_FINGERPRINT =
            "pending_pair_fingerprint";
    static final String PREF_PENDING_PAIR_NONCE = "pending_pair_nonce";
    static final String PREF_PENDING_PAIR_EXPIRES =
            "pending_pair_expires";
    // v2.9 待系统确认的安装（内部版）：等待超时/进程重启后，
    // 迟到的 STATUS_SUCCESS 仍能对账成成功，不丢分身记录。
    static final String PREF_PENDING_INSTALL_PKG =
            "pending_install_pkg";
    static final String PREF_PENDING_INSTALL_LABEL =
            "pending_install_label";
    static final String PREF_PENDING_INSTALL_SESSION =
            "pending_install_session";
    static final String PREF_PENDING_INSTALL_START =
            "pending_install_start";
    static final String PREF_PENDING_INSTALL_CONFIRM_SINCE =
            "pending_install_confirm_since";
    // v3.2 待核实的取消双开（内部版落盘，迟到成功可对账）。
    static final String PREF_WORK_UNINSTALL_PKG =
            "work_uninstall_pkg";
    static final String PREF_WORK_UNINSTALL_LABEL =
            "work_uninstall_label";
    static final String PREF_WORK_UNINSTALL_STATE =
            "work_uninstall_state";
    static final String PREF_WORK_UNINSTALL_MSG =
            "work_uninstall_msg";
    static final String PREF_WORK_UNINSTALL_START =
            "work_uninstall_start";
    // v3.0 安装政策状态摘要（内部版落盘，诊断页/ping 读取）。
    static final String PREF_INSTALL_POLICY_DIAG =
            "install_policy_diag";
}
