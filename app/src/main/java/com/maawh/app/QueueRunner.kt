package com.maawh.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 队列执行器：从 MainActivity 抽出的调度核心（第 1 步结构收口，逻辑零改动）。
 *
 * 职责：按计划顺序跑任务（「启动」「关闭游戏」两个特殊分支 + 清单任务），
 * 跟读引擎日志按性质报错、失败不中断队列、静音/跑完关游戏等收尾。
 * UI 触点全部经由 [Callbacks]（已在主线程回调），本类不持有任何视图。
 *
 * 线程约定：[run] 是阻塞函数，在后台线程调用；除 [Callbacks.onLog]（线程安全，
 * 任意线程可调）外，其余回调均切到主线程发出。
 */
class QueueRunner(
    private val context: Context,
    private val whmxDir: File,
    private val logDir: File,
    private val manifest: TaskPack.Manifest?,
    private val cb: Callbacks
) {

    interface Callbacks {
        fun onLog(msg: String, level: LogLevel)
        fun onRunState(text: String, colorRes: Int)
        /** 队列开始：开始按钮切「停止任务」 */
        fun onQueueStarted()
        /** 队列结束：按钮复位为「开始任务」 */
        fun onQueueFinished()
        /** 队列收尾结果（与任务历史同源，在 onQueueFinished 前发出）；定时任务用它把结果记回条目，默认空实现 */
        fun onQueueResult(ok: Boolean, failed: List<String>, stopped: Boolean) {}
        /** 「启动」任务投屏前先置虚拟屏标志（App 内存态） */
        fun onVdFlagSet()
        /** 「启动」任务已投屏（收口前）：刷新预览 + 状态行「游戏已进虚拟屏，收口中…」 */
        fun onGameEnteredVd()
        /** 「关闭游戏」任务执行完：虚拟屏一并关闭（App 侧清标志/收悬浮窗/停保活） */
        fun onVdClosed()
        /** 虚拟屏标志当前值（收尾决定保活去留用） */
        fun isVdOn(): Boolean
        /** 队列收尾是否保持游戏静音：手动「关闭游戏声音」开着，或「游戏启动后关闭游戏声音」开着且虚拟屏还活着 */
        fun holdGameMute(vdAlive: Boolean): Boolean
        fun onToast(msg: String)
    }

    @Volatile
    var running = false
        private set

    @Volatile
    var stopRequested = false
        private set

    /** 当前在跑的任务显示名（状态行用；任务循环写、引擎事件线程读） */
    @Volatile
    private var currentLabel: String? = null

    /** 最近一次上报到状态行的节点名（同节点不重复刷） */
    private var lastNode: String? = null

    // ---- OCR记录（【OCR记录】节点，2026-10-15 加）----
    // 引擎识别成功事件（Node.Recognition.Succeeded）的 details 里带 reco_details，
    // OCR 时有识别出的文本明细 —— 这是"识别文本出引擎"的唯一通道（协议本身没有
    // 变量/返回值概念，也没注册 Custom Action）。清单 type=record 参数声明了
    // 「记录节点生成名 → 参数名」，App 靠它把文本归属到参数。
    /** 节点生成名 → 参数名（run 开头现读清单；构造传入的 manifest 可能是旧版） */
    @Volatile
    private var recordVars: Map<String, String> = emptyMap()

    /** 当前任务的记录值（引擎线程写、队列线程收尾读），同名参数后值覆盖前值 */
    private val taskRecords = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 整个队列的记录（任务名 → (参数名 → 值)），收尾一次性输出 + 进任务历史 */
    private val queueRecords = java.util.LinkedHashMap<String, Map<String, String>>()

    /**
     * 体力类记录值（「当前/上限」形）的回满预计后缀：`预计 HH:mm 回满`，跨天带日期。
     * 按 MAA 的口径（MaaAssistantArknights FightSettings：识别值 + 6min/点 从识别时刻
     * 外推）计算；非 a/b 形、已满或异常值返回 null（原样显示）。
     */
    private fun sanityEtaSuffix(text: String): String? = runCatching {
        val m = Regex("""^(\d{1,5})\s*/\s*(\d{1,5})$""").find(text.trim()) ?: return null
        val cur = m.groupValues[1].toLong()
        val max = m.groupValues[2].toLong()
        if (max <= 0L || cur >= max) return null
        val minutes = (max - cur) * SANITY_REGEN_MIN_PER_POINT
        val cal = java.util.Calendar.getInstance().apply { add(java.util.Calendar.MINUTE, minutes.toInt()) }
        val fmt = java.text.SimpleDateFormat(
            if (minutes >= 24 * 60) "M月d日HH:mm" else "HH:mm",
            Locale.getDefault()
        )
        "预计 ${fmt.format(cal.time)} 回满"
    }.getOrNull()

    /** 进程/帧流守护线程的退出旗标（见 startGameWatchdog） */
    @Volatile
    private var watchdogStop = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun notify(block: () -> Unit) {
        mainHandler.post(block)
    }

    // ---- 引擎实时事件（第 2 步）----
    // 事件在引擎线程进来，这里只挑关键的处理：当前节点刷状态行、控制器动作失败即时上报。
    // 节点级成败细节（识别没过/等超时的归因）仍由 EngineLog 日志轮询负责——日志文本里有
    // 模板/阈值/ROI 提示，事件 json 里没有。
    private val engineListener: (MaaEvent) -> Unit = { ev -> onEngineEvent(ev) }

    private fun onEngineEvent(ev: MaaEvent) {
        when (ev.msg) {
            MaaBridge.MaaMsg.NODE_STARTING -> {
                val n = ev.nodeName ?: return
                if (n == lastNode) return
                lastNode = n
                val label = currentLabel ?: return
                // 状态行显示当前节点（running 检查防收尾结算态被迟到事件覆盖）
                notify { if (running) cb.onRunState("执行中: $label · 节点 $n", R.color.accent) }
            }
            MaaBridge.MaaMsg.NODE_RECO_SUCCEEDED -> {
                // 【OCR记录】：识别命中 → 抠出 OCR 文本记入参数（实时打一行）。
                // 没配记录节点时 map 为空，这里第一个判断就出去，零开销
                if (recordVars.isEmpty()) return
                // 排障三件套之二：映射非空却始终不见这行 = 事件根本没到 App
                //（sink/引擎侧问题）；这行有、📋 行没有 = 事件里的节点名对不上映射
                cb.onLog("📡 识别事件: ${ev.nodeName ?: "?"}", LogLevel.TRACE)
                var n = ev.nodeName ?: return
                if (n !in recordVars) {
                    // 循环体里的记录节点只有展开份名（VF_x_03_L2_Hit）——剥 _L<k> 再查
                    n = n.replace(Regex("(_L\\d+)+(?=_Hit$|$)"), "")
                }
                val label = recordVars[n] ?: return
                val text = ocrTextOf(ev.details)
                // 「当前/上限」形的体力值在命中时就固化回满预计（实时/汇总/结束行/历史
                // 四处显示同一串）；单值（如主页体力 999）原样
                val shown = if (text.isBlank()) "（未识别到文本）"
                else text + (sanityEtaSuffix(text)?.let { "（$it）" } ?: "")
                taskRecords[label] = shown
                cb.onLog("📋 $label = $shown", LogLevel.INFO)
            }
            MaaBridge.MaaMsg.CTRL_FAILED ->
                cb.onLog("控制器动作失败（截图/点击/滑动注入，详见引擎日志）", LogLevel.WRN)
            MaaBridge.MaaMsg.TASK_STARTING ->
                cb.onLog("引擎任务开始: ${ev.entry ?: ev.nodeName ?: "?"}", LogLevel.TRACE)
        }
    }

    /**
     * 从识别成功事件 details 里抠 OCR 文本：reco_details.detail.all[] 里取分数最高、
     * 文本非空的一条（与 EngineLog.recoSummary 同一张明细表）。明细形状随引擎版本
     * 可能变化，任何一步取不到都返回 ""，绝不抛异常（这里跑在引擎线程）。
     */
    private fun ocrTextOf(detailsJson: String): String = runCatching {
        val reco = JSONObject(detailsJson).optJSONObject("reco_details") ?: return ""
        val all = reco.optJSONObject("detail")?.optJSONArray("all") ?: return ""
        var best: JSONObject? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in 0 until all.length()) {
            val o = all.optJSONObject(i) ?: continue
            val t = o.optString("text", "")
            if (t.isBlank()) continue
            val s = o.optDouble("score", 0.0)
            if (best == null || s >= bestScore) { best = o; bestScore = s }
        }
        best?.optString("text", "") ?: ""
    }.getOrDefault("")

    fun requestStop() {
        stopRequested = true
        MaaBridge.requestStop()
    }

    /** 执行队列（阻塞，后台线程调用）。muteEnabled=手动静音；autoMuteEnabled=游戏启动后自动静音 */
    fun run(
        planTasks: List<TaskItem>,
        muteEnabled: Boolean,
        autoMuteEnabled: Boolean,
        closeAfterEnabled: Boolean
    ) {
        current = this
        RunLogStore.begin(context, "队列", planTasks.size)
        // 队列抬头（对标 maameow 的「开始执行任务，共 N 项」+ 设备内存）
        cb.onLog("开始执行任务，共 ${planTasks.size} 项：${planTasks.joinToString(" → ") { it.label }}", LogLevel.INFO)
        cb.onLog(memoryInfoText(), LogLevel.INFO)
        val queueStart = android.os.SystemClock.elapsedRealtime()
        val startWall = System.currentTimeMillis()   // 历史记录用墙上时钟
        running = true
        stopRequested = false
        MaaBridge.clearStop()
        notify {
            cb.onQueueStarted()
            cb.onRunState("任务运行中…", R.color.accent)
            KeepAliveService.start(context, "准备执行 ${planTasks.size} 项任务", 0, planTasks.size)
        }

        // 仅对游戏静音（appops 按包拒绝其播放音频）：不动系统音量，音量键也不影响。
        // 两个来源：手动「关闭游戏声音」开关、「游戏启动后关闭游戏声音」开关。
        // 先落持久化标记再 deny（顺序不能反，对齐 maameow）：进程崩溃后重启凭标记自愈，
        // 没标记的静音 = 永久静音。收尾按 holdGameMute 决定保持还是恢复。
        val wantMute = muteEnabled || autoMuteEnabled
        if (wantMute) {
            GameAudioMarker.mark(context, MaaConst.gamePkg)
            val ok = ShizukuShell.setGameAudioMuted(true)
            // 预埋延时恢复孤儿：任务中 App 被强杀（force-stop 无任何回调）时，
            // 死亡前最后一个孤儿在 90 秒内醒来（虚拟屏已死且 deny 挂着 → 清除）
            runCatching { ShizukuShell.scheduleGameAudioRestoreGuard() }
            if (ok) {
                cb.onLog(
                    if (autoMuteEnabled && !muteEnabled) "已按「游戏启动后关闭游戏声音」静音游戏" else "已单独静音游戏（系统音量不受影响）",
                    LogLevel.INFO
                )
            } else {
                cb.onLog("游戏静音失败（Shizuku 是否在线？），本次运行游戏仍有声音", LogLevel.WRN)
            }
        }

        // OCR记录映射：现读清单（构造传入的 manifest 是 App 启动时的旧版，编辑器刚
        // 「同步到手机」的记录节点不重启也要生效）；读取失败回退构造传入版
        recordVars = (runCatching { TaskPack.load(whmxDir) }.getOrNull() ?: manifest)
            ?.recordVars ?: emptyMap()
        queueRecords.clear()
        // 排障三件套之一：这行不出现 = 清单里没有 record 参数/解析失败（映射为空，
        // 后面的识别事件会被第一个判断全部放走）
        if (recordVars.isNotEmpty()) {
            cb.onLog(
                "OCR记录：清单映射 ${recordVars.size} 个节点（参数：" +
                    recordVars.values.toSortedSet().joinToString("、") + "）",
                LogLevel.INFO
            )
        }
        // 订阅引擎实时事件（finally 里必须摘掉：Tasker 每任务重建，但监听器按队列生命周期走）
        MaaBridge.addEngineEventListener(engineListener)
        try {
            // M4-④a：以服务端权威状态同步虚拟屏路由(截图/点击目标屏)
            ShizukuShell.syncVdMode()
            var ok = true
            val failed = ArrayList<String>()
            // 虚拟屏没建起来（如 Android 12 上带 TRUSTED 被拒）：后续任务会操作物理屏，必须中止
            var vdDead = false
            // 设置页·功能「任务运行失败后是否继续运行其它任务」：开 = 失败只记汇总跑完队列；
            // 关（默认）= 首个失败立即中止。run 开头读一次即可（设置页改开关只影响下一次运行）
            val continueOnFail = runCatching { QueueStore.load(context)?.continueOnFail ?: false }.getOrDefault(false)
            // 跟读引擎日志：把"识别失败 / 超时 / 节点失败 / 包校验失败"按性质打进日志区
            val stopTail = startEngineLogTail()
            // 进程/帧流守护：远端用户报"游戏进虚拟屏一瞬间就没然后了"时，识别超时日志分不清
            // 是【加载慢】还是【进程被杀、画面停在最后一帧】——后者等多久都不可能识别成功
            val stopWatchdog = startGameWatchdog()
            try {
                for ((idx, item) in planTasks.withIndex()) {
                    if (stopRequested) {
                        cb.onLog("任务已停止：剩余队列不再执行", LogLevel.INFO)
                        break
                    }
                    notify {
                        cb.onRunState("执行中: ${item.label}", R.color.accent)
                        // 通知进度：total>0 时通知带进度条 + 停止按钮（锁屏可停）
                        KeepAliveService.start(
                            context, "正在 ${idx + 1}/${planTasks.size}：${item.label}",
                            idx + 1, planTasks.size
                        )
                        // 悬浮进度条同步（App 在后台时由 MainActivity.onStop 弹出）
                        FloatingPanel.update("▶ ${idx + 1}/${planTasks.size} ${item.label}")
                    }
                    currentLabel = item.label
                    lastNode = null
                    taskRecords.clear()     // 记录值按任务隔离：上一个任务的残留不带到这一个
                    // 日志 hint 的 override 感知每任务重置：「启动/关闭游戏」这类
                    // 不带参数的分支不残留上一个任务的参数（EngineLog.hintFor 用）
                    EngineLog.liveOverride = null
                    cb.onLog("开始任务：${item.label}", LogLevel.TRACE)
                    val taskStart = android.os.SystemClock.elapsedRealtime()
                    val r = try {
                        if (item.entry == "启动" || item.name == "启动") {
                            // 「启动」= 先进虚拟屏把游戏投进去，再用引擎收口到主页
                            notify { cb.onVdFlagSet() }
                            val vd = ShizukuShell.startVirtualGame()
                            cb.onLog(vd, LogLevel.INFO)
                            // AudioHardening 反制：闩锁跨会话存活，进虚拟屏就主动放行游戏音频
                            // （任一静音开关开着则改为确保静音——游戏本来就该被静音）
                            if (muteEnabled || autoMuteEnabled) {
                                runCatching { GameAudioMarker.mark(context, MaaConst.gamePkg) }
                                runCatching { ShizukuShell.setGameAudioMuted(true) }
                            } else {
                                runCatching { ShizukuShell.assertGameAudioAllowed() }
                            }
                            notify { cb.onGameEnteredVd() }
                            if (ShizukuShell.syncVdMode()) {
                                // ★「包体」选择（官服/B服）：运行时切全局游戏包名——进程检测/
                            // force-stop/静音/服务端游戏启动全部跟随；并写回设置页的持久化
                            when (item.selection.caseOf["包体"]) {
                                // 口径（用户确认）：官服 = laigu（现用包），B服 = wuhua.bilibili
                                // 口径（用户确认）：官服 = laigu（现用包），B服 = wuhua.bilibili
                                "官服" -> MaaConst.gamePkg = MaaConst.GAME_PKG_LAIGU
                                "B服" -> MaaConst.gamePkg = MaaConst.GAME_PKG_WUHUA
                            }
                            if (item.selection.caseOf.containsKey("包体")) {
                                context.getSharedPreferences("maawh_settings", Context.MODE_PRIVATE)
                                    .edit().putString("game_pkg", MaaConst.gamePkg).apply()
                                runCatching { ShizukuShell.syncGamePackage() }
                                // 双渠道互斥：另一渠道的游戏残留进程会占着虚拟屏干扰前台判定
                                //（实测两个游戏进程并存时 laigu 冷启动加载页与 wuhua 残留窗口互相打架）
                                val otherPkg =
                                    if (MaaConst.gamePkg == MaaConst.GAME_PKG_LAIGU) MaaConst.GAME_PKG_WUHUA
                                    else MaaConst.GAME_PKG_LAIGU
                                runCatching { ShizukuShell.execBlocking("am", "force-stop", otherPkg) }
                            }
                            // ★ 与通用分支同款：现读清单构建 override——「启动」流程
                                //   加了【开关】/【输入】参数后（切换账号/手机号），此前这里
                                //   硬编码 "{}"，全部参数被静默丢弃（引擎按生成物默认拓扑跑，
                                //   开关永远默认档、expected 永远是节点占位文字，2026-11-24 实锤）
                                val manifestNow = runCatching { TaskPack.load(whmxDir) }.getOrNull() ?: manifest
                                val override = manifestNow?.let { m ->
                                    m.tasks.firstOrNull { it.name == item.name || it.entry == item.entry }
                                        ?.let { TaskPack.buildOverride(m, it, item.selection) }
                                } ?: "{}"
                                EngineLog.liveOverride =
                                    runCatching { JSONObject(override) }.getOrNull()
                                cb.onLog("pipeline_override: $override", LogLevel.INFO)
                                val rr = MaaBridge.runTask(whmxDir, item.entry, logDir, override) { msg ->
                                    notify { cb.onLog(msg, LogLevel.TRACE) }
                                }
                                notify {
                                    cb.onRunState(
                                        if (rr) "游戏已进入主页(虚拟屏)" else "✗ 到主页失败",
                                        if (rr) R.color.ok_green else R.color.err_red
                                    )
                                }
                                rr
                            } else {
                                // 虚拟屏没建起来 = 后面每个任务都会拿物理屏当游戏画面（截图走
                                // screencap -p、点击打在手机屏幕上），所以不能当成功继续跑。
                                vdDead = true
                                cb.onLog(
                                    "✗ 虚拟屏未就绪（原因见上方 start_err / vd_flags_denied 那几行）：" +
                                        "后续任务的截图与点击会落到手机物理屏上，已中止本次队列。" +
                                        "请把这几行日志反馈给开发者。",
                                    LogLevel.ERR
                                )
                                false
                            }
                        } else if (item.entry == "关闭游戏" || item.name == "关闭游戏") {
                            // 关闭游戏：强杀游戏进程（放在一键长草末尾，跑完即退出游戏）
                            cb.onLog("关闭游戏：force-stop ${MaaConst.gamePkg}", LogLevel.INFO)
                            val wasRunning = gameAlive()
                            val cmdOk = runCatching {
                                ShizukuShell.execBlocking("am", "force-stop", MaaConst.gamePkg)
                            }.isSuccess
                            // force-stop 是异步清理：本机游戏主进程约 1GB，实测要几秒才真正消失，
                            // 所以轮询到 10s 再下结论，别在进程还在收尾时就报失败
                            var alive = wasRunning
                            var waited = 0
                            while (cmdOk && alive && waited < 10_000) {
                                Thread.sleep(500)
                                waited += 500
                                alive = gameAlive()
                            }
                            when {
                                !cmdOk -> cb.onLog("✗ 关闭游戏失败：force-stop 未能执行（Shizuku 是否在线？）", LogLevel.INFO)
                                !wasRunning -> cb.onLog("游戏本来就没在运行", LogLevel.INFO)
                                alive -> cb.onLog("✗ 关闭游戏：命令已执行，但 10s 后游戏进程仍在 ${gamePids()}", LogLevel.INFO)
                                else -> cb.onLog("✓ 游戏已退出（force-stop 后 ${waited}ms 内）", LogLevel.INFO)
                            }
                            if (cmdOk && !alive && cb.isVdOn()) {
                                // 游戏关了虚拟屏也没存在意义：一并关闭，切后台不再弹悬浮窗
                                runCatching { ShizukuShell.stopVirtual() }
                                notify { cb.onVdClosed() }
                                cb.onLog("虚拟屏已同步关闭", LogLevel.INFO)
                            }
                            cmdOk && !alive
                        } else if (item.entry == "外勤见闻识别" || item.name == "外勤见闻识别") {
                            // 外勤见闻识别：宿主 OCR 扫描（引擎不参与），用户须先手动停在见闻列表页；
                            // 名单随包 assets/waiqin/roster.json，每次运行从全 0 开始
                            val ocr = GachaOcrFactory.create(context) { msg ->
                                cb.onLog(msg, LogLevel.TRACE)
                            }
                            WaiQinScan(context, ocr, { msg, lv -> cb.onLog(msg, lv) }) { stopRequested }
                                .scan()
                        } else if (item.entry == "仓库识别" || item.name == "仓库识别") {
                            // 仓库识别：依次识别 资源→徽章→票券 三仓（导航 pipeline + 宿主
                            // 扫描 + 落盘）；单仓失败记汇总继续下一仓，已完成的照常保存
                            val ocr = GachaOcrFactory.create(context) { msg ->
                                cb.onLog(msg, LogLevel.TRACE)
                            }
                            val cats = listOf(
                                "resource" to "VF_仓库识别",
                                "badge" to "VF_仓库识别徽章",
                                "ticket" to "VF_仓库识别票券"
                            )
                            val failedCats = ArrayList<String>()
                            for ((cat, entry) in cats) {
                                if (stopRequested) break
                                val catName = WarehouseStore.catName(cat)
                                cb.onLog("仓库识别：$catName——导航到【物资库-$catName】页…", LogLevel.INFO)
                                val navOk = MaaBridge.runTask(whmxDir, entry, logDir, "{}") { msg ->
                                    notify { cb.onLog(msg, LogLevel.TRACE) }
                                }
                                if (!navOk) {
                                    failedCats.add("$catName（导航失败）")
                                    cb.onLog("↷ $catName 导航失败，跳过继续下一仓", LogLevel.WRN)
                                    continue
                                }
                                try {
                                    val r = ResourceWarehouseScan(
                                        context, cat, ocr,
                                        { msg, lv -> cb.onLog(msg, lv) }
                                    ) { stopRequested }.scanBlocking(onProgress = { p ->
                                        notify { cb.onRunState(p, R.color.accent) }
                                    })
                                    WarehouseStore.save(context, cat, r.counts)
                                    cb.onLog("✓ $catName 识别完成：${r.counts.size} 种（${r.pages} 页），已保存", LogLevel.SUCCESS)
                                } catch (e: Throwable) {
                                    failedCats.add("$catName（${e.message}）")
                                    cb.onLog("↷ $catName 识别失败：${e.message}，继续下一仓", LogLevel.WRN)
                                }
                            }
                            when {
                                stopRequested -> false
                                failedCats.isEmpty() -> true
                                else -> {
                                    cb.onLog("✗ 仓库识别部分未完成：${failedCats.joinToString("、")}", LogLevel.ERR)
                                    false
                                }
                            }
                        } else if (item.entry == "智能刷材料" || item.name == "智能刷材料") {
                            // 智能刷材料：宿主编排（引擎不参与主循环）——读目标/库存算缺口，
                            // 逐关构造 pipeline_override 跑 VF_刷活动关/VF_清体力/VF_实验室，
                            // 本地库存扣账重算，直到全部达标/刷关失败（体力不足）/轮数上限
                            MaterialKeepRunner(
                                context,
                                whmxDir,
                                logDir,
                                item.selection,
                                { msg, lv -> cb.onLog(msg, lv) },
                                { text -> notify { cb.onRunState(text, R.color.accent) } }
                            ) { stopRequested }.run()
                        } else {
                            // 其余任务：按清单 option 生成 pipeline_override 后交给引擎
                            // （name 对不上时用 entry 兜底：adb 直达入口的 TaskItem 只有 entry 可用）
                            // ★ 每次执行现读清单：构造传入的 manifest 是 App 启动时的旧版，
                            //   编辑器「同步到手机」改了 interface.json（参数定义/注入键）后
                            //   不重启也生效。读取失败/文件缺失回退内存版，别让任务没参数跑。
                            val manifestNow = runCatching { TaskPack.load(whmxDir) }.getOrNull() ?: manifest
                            val override = manifestNow?.let { m ->
                                m.tasks.firstOrNull { it.name == item.name || it.entry == item.entry }
                                    ?.let { TaskPack.buildOverride(m, it, item.selection) }
                            } ?: "{}"
                            EngineLog.liveOverride =
                                runCatching { JSONObject(override) }.getOrNull()
                            cb.onLog("pipeline_override: $override", LogLevel.INFO)
                            MaaBridge.runTask(whmxDir, item.entry, logDir, override) { msg ->
                                notify { cb.onLog(msg, LogLevel.TRACE) }
                            }
                        }
                    } catch (e: Throwable) {
                        cb.onLog("任务异常: $e", LogLevel.ERR)
                        false
                    }
                    cb.onLog(
                        when {
                            stopRequested -> "已停止任务：${item.label}（耗时 ${costText(taskStart)}）"
                            r -> "完成任务：${item.label} · 耗时 ${costText(taskStart)}"
                            else -> "任务失败：${item.label} · 耗时 ${costText(taskStart)}"
                        },
                        when {
                            stopRequested -> LogLevel.WRN
                            r -> LogLevel.SUCCESS
                            else -> LogLevel.ERR
                        }
                    )
                    // 记录值按任务登记进 queueRecords（输出统一在队列收尾、报错归类
                    // 的下面，2026-10-15 用户要求的位置）；实时行在命中时已打过
                    if (taskRecords.isNotEmpty()) {
                        queueRecords[item.label] = taskRecords.toMap()
                    }
                    // 显示守护报告（StartApp 之后 45s 内的帧流/漂移记录）：守护跑在服务端，
                    // 任务一结束就取回来打出来，免得要等下一次 StartApp 才带得出来
                    runCatching { ShizukuShell.takeGuardReport() }
                        .getOrNull()?.let { cb.onLog("虚拟屏守护: $it", LogLevel.INFO) }
                    if (!r) {
                        // 失败策略（设置页·功能「任务运行失败后是否继续运行其它任务」）：
                        // 开（默认）= 只记汇总、跑完队列——否则末尾的收尾项（如「关闭游戏」）
                        //   会因前面任一任务失败而静默不执行，用户勾了却没生效，很难查；
                        // 关 = 首个失败立即中止。用户主动停止不算失败，也不提示"继续执行"
                        ok = false
                        if (!stopRequested) {
                            failed += item.label
                            when {
                                // 虚拟屏死了是唯一强制中止的例外：后面的任务会操作错屏，不提示"继续执行"
                                vdDead -> Unit
                                continueOnFail ->
                                    cb.onLog("↷ ${item.label} 失败，继续执行后续任务（失败的会在结束时汇总）", LogLevel.WRN)
                                else ->
                                    cb.onLog("■ ${item.label} 失败，按设置中止队列（可在设置·功能里改回「失败后继续」）", LogLevel.WRN)
                            }
                        }
                    }
                    if (vdDead || (!r && !stopRequested && !continueOnFail)) break
                }
            } finally {
                stopTail()          // 收尾：把折叠掉的重复次数与归类小结打出来
                stopWatchdog()
            }
            // OCR记录汇总（2026-10-15 用户要求放在报错归类下面）：实时行在命中时已打过，
            // 这里把整轮队列记录到的参数一次性列出（多任务队列也统一在收尾看）。
            // 只列真命中过的参数——声明了但没识别到的，App 不知道它该出现，不冒充
            if (queueRecords.isNotEmpty()) {
                for ((task, recs) in queueRecords) {
                    cb.onLog("—— $task 记录汇总 ——", LogLevel.INFO)
                    for ((label, text) in recs) {
                        cb.onLog("📋 $label = ${text.ifBlank { "（未识别到）" }}", LogLevel.INFO)
                    }
                }
            }
            // 任务结束：勾选「游戏启动后关闭游戏声音」时，
            // 若游戏仍在运行（虚拟屏未退出）则保持静音效果，不主动恢复声音；
            // 仅当游戏已退出（如本队列末尾勾选了关闭游戏）才恢复音量。
            // 这里的调用必须兜异常：Shizuku 若在任务期间被系统回收，execBlocking 会抛异常，
            // 而本协程没有外层 catch —— 未捕获异常会直接把 App 打崩（虚拟屏也随之没）。
            // 「任务自动结束时关闭游戏」只在非手动停止时执行：用户点「停止任务」是主动介入，
            // 多半还要继续手动操作游戏/挂机，此时关游戏不符合预期；自然跑完与失败结束才关
            if (closeAfterEnabled && !stopRequested) {
                // 收尾时检测：游戏还在运行才 force-stop，不在（途中已自行退出/被关）就跳过
                if (gameAlive()) {
                    runCatching { ShizukuShell.execBlocking("am", "force-stop", MaaConst.gamePkg) }
                    cb.onLog("✓ 检测到游戏仍在运行，已关闭游戏", LogLevel.INFO)
                } else {
                    cb.onLog("游戏已不在运行，跳过关闭", LogLevel.INFO)
                }
                // 与【关闭游戏】任务同口径：游戏关了虚拟屏一并关闭，切后台不再弹悬浮窗
                if (cb.isVdOn()) {
                    runCatching { ShizukuShell.stopVirtual() }
                    notify { cb.onVdClosed() }
                    cb.onLog("虚拟屏已同步关闭", LogLevel.INFO)
                }
            }
            // 收尾体检：Shizuku 掉了要说清"不是 MaaWH 关的"并给出保活办法，
            // 否则用户只会看到下次打开时必须重新启用 Shizuku
            if (!shizukuRunning()) {
                cb.onLog(
                    "Shizuku 已离线（MaaWH 全程只对游戏包名下命令，不会关闭 Shizuku；" +
                        "通常是 ColorOS 回收了后台进程）。请到【快捷选项 → 防后台被杀设置】" +
                        "把 MaaWH 与 Shizuku 加入电池优化白名单，并在 Shizuku 里开启 Watchdog。",
                    LogLevel.WRN
                )
            }

            // 队列历史：落盘一条（时间/任务数/失败名单/是否停止/耗时/OCR记录），重启可查
            val totalText = costText(queueStart)
            HistoryStore.append(
                context,
                HistoryStore.Entry(
                    time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(startWall)),
                    planCount = planTasks.size,
                    failed = failed.toList(),
                    stopped = stopRequested,
                    costText = totalText,
                    records = queueRecords.toMap()
                )
            )
            RunLogStore.end(
                (when {
                    stopRequested -> "已停止 · $totalText"
                    ok -> "全部完成 · $totalText"
                    else -> "失败 ${failed.size}/${planTasks.size} · $totalText"
                } + recordsDigest())
            )
            cb.onQueueResult(ok = ok, failed = failed.toList(), stopped = stopRequested)

            notify {
                running = false
                cb.onQueueFinished()
                // 队列收工：虚拟屏还活着就继续保活（游戏还在屏上，App 一死屏就没了），否则停服务
                if (cb.isVdOn()) {
                    KeepAliveService.start(context, context.getString(R.string.keepalive_vd))
                } else {
                    KeepAliveService.stop(context)
                }
                // 悬浮窗不收（虚拟屏画面还在看），只更新状态行
                FloatingPanel.update(
                    when {
                        stopRequested -> "◼ 已停止 · ${totalText}"
                        ok -> "✓ 队列完成 · ${totalText}"
                        else -> "✗ 失败 ${failed.size}/${planTasks.size} · ${totalText}"
                    }
                )
                when {
                    stopRequested -> {
                        cb.onRunState("✓ 任务已停止", R.color.ok_green)
                        cb.onToast("任务已停止")
                        cb.onLog("任务已停止（已跑 ${totalText}）", LogLevel.WRN)
                    }
                    ok -> {
                        cb.onRunState("✓ 全部任务完成", R.color.ok_green)
                        cb.onToast("全部任务完成")
                        cb.onLog("全部任务完成，共 ${planTasks.size} 项 · 总耗时 ${totalText}", LogLevel.SUCCESS)
                    }
                    else -> {
                        // 失败任务点名到运行状态行：否则"哪个任务失败了"只能去日志里翻
                        val names = failed.joinToString("、")
                        cb.onRunState("✗ 失败：$names", R.color.err_red)
                        cb.onToast("有任务失败：$names")
                        cb.onLog("任务结束：${failed.size}/${planTasks.size} 项失败（$names）· 总耗时 $totalText", LogLevel.ERR)
                    }
                }
            }
        } catch (e: Throwable) {
            // 兜底：run() 里任何未捕获异常都不能留着打死 App（虚拟屏随之没）
            running = false
            cb.onLog("队列执行异常: $e", LogLevel.ERR)
            HistoryStore.append(
                context,
                HistoryStore.Entry(
                    time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(startWall)),
                    planCount = planTasks.size,
                    failed = listOf("队列异常"),
                    stopped = true,
                    costText = costText(queueStart),
                    records = queueRecords.toMap()
                )
            )
            FloatingPanel.update("◼ 队列异常")
            cb.onQueueResult(ok = false, failed = listOf("队列异常"), stopped = true)
            notify {
                cb.onQueueFinished()
                if (!cb.isVdOn()) KeepAliveService.stop(context)
            }
        } finally {
            MaaBridge.removeEngineEventListener(engineListener)
            // 游戏静音保持/恢复决策（2026-09-19 拆双开关）：
            // 游戏已不在跑（跑完关游戏/自己退出）→ 一律恢复，杜绝残留；
            // 游戏还活着且宿主说保持（手动「关闭游戏声音」开着，或「游戏启动后关闭游戏声音」
            // 开着且虚拟屏还活着=挂机静音）→ 不动；否则恢复。
            // 标记是唯一事实来源（手动开关的立即动作也走标记），恢复幂等：标记不在就什么都不做。
            if (GameAudioMarker.marked(context) != null) {
                val vdAlive = runCatching { ShizukuShell.syncVdMode() }.getOrDefault(false)
                val gameAlive = gameAlive()
                if (!gameAlive || !cb.holdGameMute(vdAlive)) {
                    if (GameAudioMarker.restoreIfNeeded(context)) {
                        cb.onLog("已恢复游戏声音", LogLevel.TRACE)
                    } else if (ShizukuShell.isGameAudioMuted()) {
                        cb.onLog(
                            "⚠ 游戏静音恢复失败（Shizuku 掉线？）：游戏会暂时没声，" +
                                "下次打开 MaaWH 会自动恢复，或执行 appops reset ${MaaConst.gamePkg}",
                            LogLevel.WRN
                        )
                    }
                }
            }
            lastNode = null
            if (current === this) current = null
        }
    }

    // ==================================================================
    // 游戏进程 / 引擎日志跟读 / 额外队列（从 MainActivity 原样搬入）
    // ==================================================================

    /** 游戏主进程是否还在跑（精确匹配进程名；Shizuku 不可用时按"在跑"处理，避免误报"已关闭"） */
    private fun gameAlive(): Boolean = gamePids().isNotEmpty()

    /**
     * 「游戏进程 / 虚拟屏帧流」守护（2026-09-28 加，只记日志、不改流程）。
     *
     * 起因：远端用户报「游戏进虚拟屏一瞬间，然后就没有然后了」，而日志里只有一串识别超时——
     * 分不清是【游戏加载慢】还是【进程被杀/卡死、虚拟屏停在最后一帧】，后者等多久都不可能
     * 识别成功（帧缓存永远返回那张旧帧）。有了这两行，下一轮看日志就能定性：
     *   ①`游戏进程消失` 意味着进程真没了（虚拟屏里什么都没了，画面定格）；
     *   ②`虚拟屏已 N 秒没有新帧` 是辅助信号——也可能是画面本身静止（游戏不动就不出帧），
     *     所以要和①一起看。状态没变化时不打日志，避免刷屏。
     */
    private fun startGameWatchdog(): () -> Unit {
        watchdogStop = false
        val t = Thread {
            var lastAlive: Boolean? = null
            var lastConsumed = -1L
            var stallMs = 0L
            while (!watchdogStop && running) {
                Thread.sleep(2000)
                val alive = gameAlive()
                if (lastAlive == null) {
                    if (alive) cb.onLog("游戏进程已在运行（${gamePids().joinToString(" ")}）", LogLevel.INFO)
                } else if (alive != lastAlive) {
                    cb.onLog(
                        if (alive) "游戏进程重新出现（${gamePids().joinToString(" ")}）"
                        else "✗ 游戏进程消失：虚拟屏里已经没有游戏了，画面会定格在最后一帧",
                        if (alive) LogLevel.INFO else LogLevel.ERR
                    )
                }
                lastAlive = alive
                if (!ShizukuShell.vdMode) continue
                val c = ShizukuShell.previewConsumedCount()
                if (lastConsumed < 0 || c != lastConsumed) {
                    lastConsumed = c
                    stallMs = 0
                } else {
                    stallMs += 2000
                    // 只提示一次；帧计数重新增长（or 下个循环）会自然归零
                    if (stallMs == 8000L) {
                        cb.onLog(
                            "虚拟屏已 8 秒没有新帧（画面停在最后一帧）——可能是游戏卡死/被系统回收，" +
                                "也可能只是画面静止；结合上面的「游戏进程」行判断",
                            LogLevel.WRN
                        )
                    }
                }
            }
        }
        t.isDaemon = true
        t.name = "maawh-game-watchdog"
        t.start()
        return { watchdogStop = true }
    }

    /**
     * 游戏主进程的 "pid name" 列表，空 = 没在跑。
     * 用 ps 精确比对进程名（pidof 只认精确名、且拿不到 pid 文案；子进程 :pushservice 不算主进程）。
     */
    private fun gamePids(): List<String> = try {
        ShizukuShell.execBlocking("ps", "-A", "-o", "PID,NAME")
            .toString(Charsets.UTF_8)
            .lineSequence()
            .map { it.trim() }
            .filter { it.split(Regex("\\s+")).lastOrNull() == MaaConst.gamePkg }
            .toList()
    } catch (e: Throwable) {
        listOf("查询失败(Shizuku 不可用)")
    }

    private fun getMusicVolume(): Int = ShizukuShell.getMusicVolume()

    private fun setMusicVolume(v: Int) = ShizukuShell.setMusicVolume(v)

    private fun shizukuRunning() = try { rikka.shizuku.Shizuku.pingBinder() } catch (e: Throwable) { false }

    /**
     * 跟读引擎日志，把"任务为什么失败"按性质打进日志区。
     *
     * 引擎只把逐节点细节写进 `files/maa_logs/maafw.log`（App 没注册引擎的通知接口，
     * 所以收不到事件流）—— 这里增量读它，解析成【识别失败】/【超时】/【节点失败】/
     * 【动作失败】/【引擎错误】/【任务包校验失败】，并**把该节点该认得什么（模板/期望文字/
     * 阈值/ROI）补在括号里**：光看节点名判断不出"是识别没过还是等超时"。
     * 同一种错 + 同一个节点连续重复只提示一次（一次运行里能重复几百次，刷屏会把
     * 有用的信息顶掉），收尾时再打一条归类小结。
     *
     * 返回一个 stop()：停止跟读并等它把小结算打完（在任务队列收尾时调用）。
     */
    private fun startEngineLogTail(): () -> Unit {
        val file = File(logDir, "maafw.log")
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val thread = Thread {
            var offset = if (file.exists()) file.length() else 0L   // 只读"从现在往后"
            var partial = ""                      // 上一轮读到的半行
            var lastKey = ""
            var repeats = 0
            var readOnce = false
            var errOnce = false
            val totals = LinkedHashMap<String, Int>()
            cb.onLog("引擎日志跟读已启动：只提示【识别失败】【超时】等错误（同一条不重复刷屏）", LogLevel.TRACE)
            fun flushRepeats() {
                if (repeats > 0) {
                    cb.onLog("   ↳ 上面这条又连续重复了 $repeats 次（同一条只提示一次）", LogLevel.TRACE)
                    repeats = 0
                }
            }
            while (!stopped.get()) {
                try {
                    if (file.exists() && file.length() < offset) {
                        offset = 0L                    // 日志轮转过 → 从头再跟
                        partial = ""
                    }
                    if (file.exists() && file.length() > offset) {
                        val len = (file.length() - offset).toInt()
                        java.io.RandomAccessFile(file, "r").use { raf ->
                            raf.seek(offset)
                            val buf = ByteArray(len)
                            raf.readFully(buf)
                            offset += len
                            val lines = (partial + String(buf, Charsets.UTF_8)).split("\n")
                            partial = lines.last()     // 可能是半行，留到下一轮
                            if (!readOnce) {
                                readOnce = true
                                cb.onLog("   ↳ 已接到引擎日志（+$len 字节，共 ${lines.size - 1} 行）", LogLevel.TRACE)
                            }
                            for (i in 0 until lines.size - 1) {
                                val ev = EngineLog.parse(lines[i], whmxDir) ?: continue
                                if (ev.key == lastKey) {
                                    repeats++
                                    continue
                                }
                                flushRepeats()
                                lastKey = ev.key
                                totals[ev.line] = (totals[ev.line] ?: 0) + 1
                                cb.onLog(ev.line, ev.kind.level)
                            }
                        }
                    }
                } catch (e: Throwable) {
                    // 读日志失败不能影响任务本身；但第一条要说一声，否则"什么都没输出"很难查
                    if (!errOnce) {
                        errOnce = true
                        val why = e.cause?.let { " ← ${it::class.java.name}: ${it.message}" } ?: ""
                        val at = e.stackTrace.firstOrNull()?.toString() ?: ""
                        cb.onLog("引擎日志跟读出错（不影响任务）：$e$why @$at", LogLevel.TRACE)
                    }
                }
                try {
                    Thread.sleep(500)
                } catch (e: InterruptedException) {
                    break
                }
            }
            flushRepeats()
            if (totals.isNotEmpty()) {
                cb.onLog("—— 本次运行的报错归类（按出现次数） ——", LogLevel.WRN)
                totals.entries.sortedByDescending { it.value }.forEach { (k, v) ->
                    cb.onLog("   ${if (v > 1) "$v × " else ""}$k", LogLevel.TRACE)
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        return {
            stopped.set(true)
            thread.join(2000)      // 等小结打完，别让它在"任务失败"之后才冒出来
            Unit
        }
    }

    /** 设备内存摘要（maameow 的日志里也有这行，顺带能看到跑任务前的内存压力） */
    private fun memoryInfoText(): String = try {
        val mi = android.app.ActivityManager.MemoryInfo()
        context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(mi)
        val avail = mi.availMem / 1024 / 1024
        val total = mi.totalMem / 1024 / 1024
        val used = if (mi.totalMem > 0) (mi.totalMem - mi.availMem) * 100 / mi.totalMem else 0
        "设备内存：可用 ${avail}MB / 共 ${total}MB（已用 ${used}%）"
    } catch (e: Throwable) {
        "设备内存：查询失败"
    }

    private fun costText(startMs: Long): String =
        String.format(Locale.getDefault(), "%.2fs", (android.os.SystemClock.elapsedRealtime() - startMs) / 1000.0)

    /** 记录摘要（收尾行用）：` ｜ 记录：启动：体力=156/240、金币=1234`；没记录返回空串 */
    private fun recordsDigest(): String {
        if (queueRecords.isEmpty()) return ""
        val body = queueRecords.entries.joinToString("；") { (task, recs) ->
            task + "：" + recs.entries.joinToString("、") { (k, v) ->
                if (v.isBlank()) "$k=未识别" else "$k=$v"
            }
        }
        return " ｜ 记录：$body"
    }

    companion object {
        /** 体力自然恢复速率：6 分钟 / 1 点（与方舟一致，2026-10-15 用户拍板；物华若有官方值再改） */
        private const val SANITY_REGEN_MIN_PER_POINT = 6L

        /** 当前队列执行器：通知栏「停止任务」按钮没有 Activity 引用，走静态入口 */
        @Volatile
        private var current: QueueRunner? = null

        /** 停止当前队列（无队列在跑时是空操作；完整语义 = stopRequested + 引擎 PostStop） */
        fun requestStopCurrent() {
            current?.requestStop()
        }

        /** 是否有队列在跑（KeepAliveService.onTaskRemoved 等无 Activity 引用的场合用） */
        fun isAnyRunning(): Boolean = current?.running == true
    }
}
