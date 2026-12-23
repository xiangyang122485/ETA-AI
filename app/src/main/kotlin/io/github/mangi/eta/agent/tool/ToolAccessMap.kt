package io.github.mangi.eta.agent.tool

/**
 * 每台设备上一次实测后的能力归属表：某条工具到底靠哪个身份能干活，只看这里，不看标签。
 *
 * 为什么要有这张表：`RootRequirement.REQUIRED` 这个标签是照着"有 su 的机器"写的，
 * 它把两类完全不同的东西混在一起——一类根本不需要特权（读屏幕状态、读日历这些走 App 自己的 API
 * 就行），一类需要的其实是**任何一条特权通道**（写设置、读日志、看系统账本），而本机最高可用权限是
 * 无线调试的 adbd（`uid=2000(shell)`）。按标签裁剪会让前者白白消失，也会让后者以为非 root 不可。
 *
 * 三档判据（每条都注明 2026-10-27 在那台 vivo 测试机 上的实测依据；没实测过的一律留在 [notOnThisDevice]，
 * 不放出来骗模型去撞墙）：
 * - [publicIdentity]：Eta 自己的 UID 加已授予的权限就能完成，**不要**绕 adb（一条 adb 命令往返 235–256 ms，
 *   本地几十毫秒）。
 * - [privilegedReady]：必须有一条特权通道；adb 开着就能跑，adb 关掉就退回不可见。
 * - [notOnThisDevice]：本机没有任何可用通道（私有目录读不到、厂商 authority 不存在、需要进程注入），
 *   或者实现还没改造完。
 */
internal object ToolAccessMap {

    /** App 身份即可完成：标签写的"必须 root"是错的。 */
    val publicIdentity: Set<String> = setOf(
        // PhoneAppTools 里有 CalendarPermissions.granted 的分支，这台机的 READ_CALENDAR 实测 granted=true。
        "list_calendars",
        // 读侧是 AudioManager + Settings.System 的公开 API；adb 只是"没有通知监听权限时"的兜底来源。
        "get_sound_state",
        "get_display_state",
        // 通知监听服务是应用权限（NOTIFICATIONS）；adb 的 cmd notification list 实测可读（返回 user|pkg|id|tag|uid 真实行），
        // 作为没有监听权限时的兜底来源，不是前提。
        "recent_notifications",
        // 同一条通知历史来源；只有"系统记忆"这个子来源要特权，工具本体在应用身份下就能干活。
        "search_personal_orders",
        // 2026-10-28：healthconnect.db 在 /data/system_ce 下、uid 2000 读不到，改由 App 自己带着
        // 用户授予的 READ_STEPS/READ_SLEEP/READ_HEART_RATE 去问 Health Connect（应用身份，不需要 adb）。
        // 未授权时 AgentToolCapabilities 会回 HEALTH_CONNECT_PERMISSION_REQUIRED，不是"本机做不到"。
        "get_health_summary",
        // 2026-10-28：便签 provider 没导出（uid 2000 下 content query 一律 Could not find provider），
        // 但原子笔记自带一个只监听 127.0.0.1 的本地 HTTP 服务——用户在便签里开启 CLI 并把令牌填进 Eta，
        // 这三条就是普通应用身份的一次本机 HTTP 调用。没填令牌时由 AgentToolCapabilities 撤下，
        // 回 NOTES_CLI_ACCESS_REQUIRED，不是"本机做不到"。
        "search_notes",
        "read_note",
        "create_note",
        // 2026-10-28 反编译本机时钟：`com.android.BBKClock/.alarmclock.HandleApiCalls` 的清单里声明了
        // DISMISS_ALARM／SNOOZE_ALARM，并要求调用方持 com.android.alarm.permission.SET_ALARM——
        // 那是 normal 权限，我们清单里已声明、装上即有。整条动作只是把意图交给时钟页面，一次 adb 命令都不用。
        "dismiss_alarm",
        "snooze_alarm",
    )

    /** 需要一条特权通道；实现发的就是普通 shell 一行命令，adb 顶替 su 后实测可用。 */
    val privilegedReady: Set<String> = setOf(
        // ps -A -o PID,RSS,NAME 实测对第三方进程给真实 RSS（com.kuaishou.nebula 112480 等）。
        "top_memory_apps",
        // dumpsys diskstats 实测出数。
        "top_storage_apps",
        // logcat：main/system 缓冲实测可读；原来的 `-t` 排在 `-b` 前面会一条都不返回，已改成先选缓冲区再限行数。
        // 2026-10-29 00:16 一次读数（uid 2000，各取 2000 行）：main 842 行里带 114 处丢弃标记、system 只有 15 行、
        // crash 470、events 2001，main 环 4 MiB。也就是"读得到"是分缓冲区的，且 main 会被按 UID 限流整段挤掉——
        // 某条日志不在结果里，只能说明这次没读到，不能当成那件事没发生过。
        "get_logcat",
        // 逐键不一样，别当成"这台机能写设置"，也别当成"这台机写不了设置"：
        // · `secure enabled_accessibility_services` 2026-10-27 实测写得回去、也读得回来（dumpsys 的
        //   Enabled/Bound services 都确认在列）；
        // · 2026-10-28 18:35 又实测了一遍**工具真正发的那条形状**（`settings --user 0 put/get/delete`）：
        //   三个命名空间自造的键都写进去并读回来过（删净复原），`system screen_off_timeout` 600000→600001→600000
        //   与 `global stay_on` 空→1→删空 也都逐条对上——**所以写侧的路是通的**，
        //   先前记的"三命名空间全部 rc=0 值不变"是把一次观测扩大成了结论，作废（见 HANDOFF §六十一）；
        // · 但确有键被 ROM 挡：`system screen_brightness` 写了不动（§十九 那条实测，`br` 仍 26、`mBrightness` 仍 0.0）。
        // 结论：成败只能看这条工具自己的读回（`verified = after == value`），任何一次"写进去了"都不作数。
        "set_setting",
        "get_device_state",
        // cmd wifi / cmd bluetooth_manager / cmd connectivity / cmd location / cmd power / cmd uimode：
        // 读侧 cmd wifi status 实测出数；写侧会真动开关，逐条开关留给他点头后再测。
        "set_device_state",
        // 2026-10-29 00:11 用本工具发的原样命令实测（uid 2000）：
        // · `pm disable-user --user 0` 与 `pm enable --user 0` 都被接受，dumpsys 的 enabled 0→3→1 逐条读回对上；
        //   解冻只能显式置成 ENABLED(1)，回不到 DEFAULT(0)——这是 adb 的既有边界，不是本工具的缺陷。
        // · `am force-stop --user 0` 也接受，但对一个不存在的包同样返回 rc=0，所以 rc 不证明进程停了；
        //   这条只能靠 stopped 位的读回（实现里就是这么判的）。进程真被 adb 的 force-stop 打死只有一次真实观测
        //   （见 AgentShellDisplayWatch 记的那次事故），今晚没复现：唯一安全的试验对象 .mod 已被卸载。
        "app_state_control",
        // content://sms 实测在 uid 2000 下直接返回真实行（read_sms_code 发的就是这条 content query）。
        "read_sms_code",
        // 写侧通道同一把：`settings --user 0 put system screen_off_timeout` 2026-10-28 18:36 实测写进去并读回来过
        // （600000→600001→600000 已还原）。亮度这条不同：键写得回去但 ROM 不照它执行（§十九 实测 `br` 不变），
        // 所以 set_brightness 的 verified 只能靠回读的实际亮度比对，实现里就是这么做的。
        "set_brightness",
        "set_screen_timeout",
        // cmd notification set_dnd 与上面同一类；未逐条实测生效，只按通道能力放出。
        "set_do_not_disturb",
        // 2026-10-27 22:05 实测：shell 能列 /storage/emulated/0/Android/data，工具里那条
        // `test -d … && find … -printf '%T@|%s|%p' | sort -rn | head` 原样跑出真实行
        // （微信 MicroMsg/<id>/image/luckymoney/… 与 QQ chatpic/{chatimg,chatraw,chatthumb} 都在）。
        // 之前按 /data/data/com.tencent.mm 判死是错的：实现读的一直是外部目录，不是私有目录。
        "search_wechat_chat_images",
        "search_qq_chat_images",
        // 2026-10-27 22:30 实测（app_process 桥，uid 2000）：这六条各返回 1 行真实数据
        // （search_media 给到 Pictures/Screenshots 里的当天截图、contacts、sms、call_log、media/external/file、audio）。
        // 之前全被记成"本机不可用"的原因是桥自己的 AttributionSource 包名写死 `root`，
        // provider 核对包名不属于这个 UID 就整批 SecurityException；换成 com.android.shell 才通。
        // 同一 uid 下 `content query` 一直读得到——所以这不是通道问题，是我们报给系统的身份写错了。
        "search_media",
        "search_files",
        "search_audio",
        "search_contacts",
        "search_messages",
        "search_call_history",
        // 2026-10-27 23:26 实测：vivo 的录音落在 /storage/emulated/0/Recordings/Record/，
        // 往那里放一个探针文件，MediaStore 立刻出行（relative_path=Recordings/Record/，date_modified 是秒），
        // 工具里那条 `relative_path LIKE '%Record%'` 原样命中；删掉文件后行也自动没了，不留幽灵。
        // 之前记成"本机不可用"是因为他还没录过音，目录是空的——空目录不等于读不到。
        "search_recordings",
        // OPPO 的时钟库在这台机器上根本不存在（ls 报 No such file），改走 `dumpsys alarm` 的登记表：
        // 2026-10-27 22:45 实测过滤后 3 行 1.2 KB、338 ms，能读出他设的 09:00 闹钟（提前提醒那条已滤掉）。
        // 只看得见已启用的闹钟，标签与重复星期看不到，所以工具结果里带 notice 说明边界。
        "list_alarms",
        // 2026-10-28 实测（uid 2000 的 app_process）：`getPrivilegedConfiguredNetworks()` 真身只卡
        // AttributionSource 自称——systemMain 上下文自称 "android" 但 uid 是 2000，校验失败后服务端
        // catch 掉异常返回 null（客户端看起来就是空列表）。把上下文换成自称 com.android.shell 的
        // AttributionSource 后同一台机返回 58 条、其中 54 条带明文 PSK，三轮 6/12/18 ms。
        // 之前记的"WifiConfigStore.xml Permission denied / cmd wifi list-saved-networks 空"
        // 只说明那两条路不通，不代表这个接口不通；他发的两个开源实现（Khh-vu、zacharee）
        // 也是同一套做法，只是用 Shizuku 拿 uid 2000 的 binder。
        "wifi_credentials",
        // 2026-10-27 23:55 实测：`content://downloads/all_downloads`（DownloadManager 的任务表）在 uid 2000 下
        // SecurityException: requires ACCESS_ALL_DOWNLOADS，那是 signature|privileged，普通 App 永远拿不到；
        // 但 MediaStore 的下载集合完全可读——本机 760 行全部 is_download=1，zip/tar.gz 逐行带
        // title/mime_type/_size/date_modified（秒）。来源换过去之后工具就有真数据。
        // 边界：看不到下载任务的进度/状态，只能看到落地的文件。
        "search_downloads",
        // 2026-10-28 实测（uid 2000 的 app_process，systemMain 上下文 + 隐藏 API 豁免）：
        // getSoftApConfiguration() 读得到当前配置（SSID/口令/频段/加密，口令只打长度与指纹），
        // getTetheredIfaces() 返回真实列表；com.android.shell 的 TETHER_PRIVILEGED 实测 granted，
        // 开关本身走公开的 startTethering/stopTethering(TetheringRequest)。
        // 打开会真断他当前网络，set 侧翻转留给他点头后再测。
        "get_hotspot",
        "set_hotspot",
        // 2026-10-28 实测（uid 2000 的 app_process）：`cmd wifi list-scan-results` 返回 13 条真实结果
        // （BSSID/频段/RSSI/SSID/Flags 齐全），`start-scan` 能触发新扫描；connect-network、add-network、
        // forget-network 三个子命令都在（同一天从 cmd wifi 的 help 里核过）。
        // 连接/删除会真切他的网络，逐次过审批；口令只做子进程参数，不进结果与日志。
        "scan_wifi",
        "connect_wifi",
        "forget_wifi",
        // 2026-10-28 实测：com.android.shell 的 SEND_SMS granted=true
        // （SYSTEM_FIXED|GRANTED_BY_DEFAULT|RESTRICTION_SYSTEM_EXEMPT），桥里直接调系统 SmsManager。
        // 发送对外可见、收不回来，自动审批档也强制确认（见 AgentApprovalCategory.OUTGOING_MESSAGE）。
        "send_sms",
        // Frida 注入整条链路都压在 adb 上：从设备取 APK、pm install 克隆包、am start/force-stop、
        // 读 logcat 取证。没有特权通道时一条都做不了，不留一条注定失败的入口。
        "frida",
        "frida_instrument",
    )

    /** 厂商数据源根本不在这台机器上：ColorOS DMP、aimemory、剪贴板历史库。 */
    val vendorApiAbsent: Set<String> = setOf(
        // 搜狗输入法剪贴板库在本机不存在（ls 报 No such file），vivo 输入法的对应库还没找。
        "search_clipboard_history",
        // 系统记忆/收藏地点/个人订单：aimemory provider 实测不存在，快照库也读不到，剩下靠进程注入。
        "search_system_memories",
        "search_saved_places",
        "search_coloros_recordings",
        "search_recording_summaries",
    ) + io.github.mangi.eta.agent.context.PersonalSearchTools.names

    /** 接口在，但厂商不导出外部动作：vivo 时钟的改/删入口全 0 条。 */
    val noExternalAction: Set<String> = setOf(
        // OPPO 的时钟库路径是 /data/user_de/0/com.coloros.alarmclock，本机 ls 报 No such file；
        // 读侧已改走 dumpsys alarm（见 privilegedReady）。计时器没有对应登记表。
        "list_active_timers",
        // 2026-10-28 在本机上按 vivo 时钟 dex 里那套私有动作查过一遍应答者：
        // `cmd package query-activities／query-receivers／query-services -a alarm.operate_alarm、
        // modify_alarm、shut_alarm、skip_once、create_alarm` **全部 0 条**。
        // 那几个字符串是语音助手内部用的，外部发不出去，所以删除/改时间仍然只有"落到时钟界面"一条路
        // ——这不是我们没找到接口，是这台机不给外部入口。
        "delete_alarm",
        "set_alarm_enabled",
        "update_alarm_time",
    )

    /** 来源在，但没有删除端点：便签的本地 HTTP 接口只给了增、改、读、搜。 */
    val noDeleteApi: Set<String> = setOf("delete_note")

    /** 本机没有可用通道：以上三类的并集，供旧代码与隐藏判断使用。 */
    val notOnThisDevice: Set<String> = vendorApiAbsent + noExternalAction + noDeleteApi

    /** 需要一条特权通道才算可用；root 入口已关，所以实际就是 adb。 */
    fun privilegedRequired(name: String): Boolean = key(name) in privilegedReady

    /**
     * 没有 ADB 时改由应用身份执行的个人数据来源：每组内的权限须全部授予，组与组之间取并集。
     *
     * 这些 provider 本来就是公开的，只是普通 App 要先拿到运行时权限；ADB 通道在时仍优先走 adb
     * （一次进程启动就能横跨多个来源，且不受单应用权限限制），adb 不在时才落到这里。
     */
    val appFallbackPermissions: Map<String, List<Set<String>>> = mapOf(
        "search_contacts" to listOf(setOf("android.permission.READ_CONTACTS")),
        "search_messages" to listOf(setOf("android.permission.READ_SMS")),
        "read_sms_code" to listOf(setOf("android.permission.READ_SMS")),
        "search_call_history" to listOf(setOf("android.permission.READ_CALL_LOG")),
        "search_media" to listOf(
            setOf("android.permission.READ_MEDIA_IMAGES"),
            setOf("android.permission.MANAGE_EXTERNAL_STORAGE"),
        ),
        "search_audio" to listOf(
            setOf("android.permission.READ_MEDIA_AUDIO"),
            setOf("android.permission.MANAGE_EXTERNAL_STORAGE"),
        ),
        "search_recordings" to listOf(
            setOf("android.permission.READ_MEDIA_AUDIO"),
            setOf("android.permission.MANAGE_EXTERNAL_STORAGE"),
        ),
        "search_files" to listOf(setOf("android.permission.MANAGE_EXTERNAL_STORAGE")),
        "search_downloads" to listOf(setOf("android.permission.MANAGE_EXTERNAL_STORAGE")),
    )

    /** 这条工具现在能不能由应用身份完成；[granted] 由调用方按当前 Context 判定。 */
    fun appReadable(name: String, granted: (String) -> Boolean): Boolean =
        appFallbackPermissions[key(name)]?.any { group -> group.all(granted) } == true

    /** 别名与正式名共用同一份判定时用这个规范化名。 */
    fun canonicalName(name: String): String = key(name)

    /** 别名（search_coloros_notes 这类）和正式名指的是同一条工具，归属必须一起算。 */
    private fun key(name: String): String = io.github.mangi.eta.agent.context.PersonalSearchTools.canonical(name)

    /**
     * 这条工具在本机能不能摆到模型眼前。
     *
     * 只有"必须特权通道、而通道没开"这一条会撤下——那是运行条件，不是设备判决。
     * 厂商数据源/时钟改删/便签删除这几张表只用于**执行失败时**给出原因码，
     * 不能拿来提前隐藏：一台 vivo 上没有的 authority，ColorOS 上可能是有的。
     */
    fun visible(name: String, privilegedAvailable: Boolean, appReadable: Boolean = false): Boolean = when {
        key(name) in publicIdentity -> true
        key(name) in privilegedReady -> privilegedAvailable || appReadable
        else -> true
    }

    /** 隐藏背后的原因码，UI 与工具结果共用一套说法。 */
    fun unavailableCode(name: String, privilegedAvailable: Boolean, appReadable: Boolean = false): String? {
        val key = key(name)
        return when {
            key in publicIdentity -> null
            key in privilegedReady && !privilegedAvailable && !appReadable ->
                if (key in appFallbackPermissions) "PERSONAL_DATA_PERMISSION_REQUIRED"
                else "ADB_IDENTITY_REQUIRED"
            else -> null
        }
    }

    /** 给模型的一句话解释：同一个原因码只需要一句，避免 20 多条逐条写。 */
    fun hintForCode(code: String): String? = when (code) {
        "VENDOR_API_ABSENT" ->
            "这台设备没有对应的厂商数据源（ColorOS DMP、系统记忆库或剪贴板历史库），换机或换系统才有；不是权限没开。"
        "CLOCK_NO_EXTERNAL_ACTION" ->
            "这台设备的时钟只开放标准 SET_ALARM 意图（新建/关闭/贪睡）；改时间与删除由系统时钟的签名权限保护，未向第三方应用或 adb 开放，属平台限制，不是残留权限没开。"
        "NOTES_NO_DELETE_API" ->
            "便签的本地接口没有删除端点；可读可建可改，删除需要用户在便签里手动完成。"
        "PERSONAL_DATA_PERMISSION_REQUIRED" ->
            "ADB 通道没有连接；在系统设置里给 Eta 授予联系人/短信/通话记录/媒体读取权限后，这几条会用应用身份直接读，不需要 ADB。"
        "VIRTUAL_SCREEN_OFF" ->
            "虚拟屏总开关没有打开；在「设置 → 虚拟屏」里启用。开启后 root 或 adb 任一执行身份都能创建该屏，不需要同时开 adb。"
        else -> null
    }
}
