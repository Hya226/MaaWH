package com.maawh.app

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 任务队列「配置」的持久化（对标 MAA-Meow 的配置管理）。
 *
 * 一套配置 = 一整套主队列：任务顺序、勾选、option 取值（次数/角色/开关）。
 * 额外队列与快捷选项（静音/跑完关游戏）是 App 级状态，不随配置走。
 *
 * 存的是按任务 name 的取值而不是队列快照，恢复时逐条与当前 interface.json 核对：
 * 清单里已删除的任务丢弃、清单新增的任务用默认值追加、值已不在该 option 的 cases 里就回默认，
 * 所以升级任务包（新增任务/改 option）后，旧配置不会把过期参数带进 pipeline_override。
 */
object QueueStore {

    private const val PREF = "maawh_queue"
    private const val KEY = "state"
    private const val SCHEMA = 2
    /** schema 1 是单队列存档，迁移成这个名字的配置 */
    private const val MIGRATED_NAME = "默认"

    /** 一个任务在配置里的取值 */
    class SavedTask(
        val name: String,
        val entry: String,
        val enabled: Boolean,
        val caseOf: Map<String, String>,
        val inputOf: Map<String, String>
    )

    /**
     * 一套配置（命名 + 主队列内容）；main 为空 = 空存档，恢复时全部任务取清单默认值。
     * dismissed 是用户从该配置队列里显式删掉的任务名：存档只记「还在队列里的」，
     * 没有删除痕迹的话，恢复时无法区分「清单新增」和「用户删除」，删除会被当新增追加回来。
     * 可选字段（老存档缺省 = 空名单，行为回到修复前）；同名任务将来重新上架清单时也会被它挡住，
     * 想找回用「新建配置」（全默认、无删除记录）。
     */
    class Profile(
        val name: String,
        val main: List<SavedTask>,
        val dismissed: Set<String> = emptySet()
    )

    /** 整份存档 */
    class State(
        val pack: String,
        val manifestVersion: String,
        val active: String,
        val profiles: List<Profile>,
        val tools: List<SavedTask>,
        val tab: String,
        val mute: Boolean,
        val closeAfter: Boolean,
        /**
         * 任务归属：任务名 → "main"（一键长草）/ "tools"（额外队列）。
         * 清单的 group 只决定**默认**归属；用户手动挪过位置的任务记在这里，
         * 否则每次开机又会被 group 拉回原处（「调试完转正式任务」就靠它）。
         * 老存档没有这个字段 → 空表 → 全部按 group 默认。
         */
        val home: Map<String, String> = emptyMap(),
        /** 「后台运行时自动画中画」开关（App 级状态）；老存档缺字段默认开 */
        val pipOn: Boolean = false,
        /**
         * 「游戏启动后关闭游戏声音」：启动任务/进虚拟屏把游戏跑起来时自动静音，
         * 游戏还挂在虚拟屏里就保持。与手动「关闭游戏声音」是两个独立开关。
         * 老存档缺字段默认关。
         */
        val autoMute: Boolean = false,
        /**
         * 「任务运行失败后是否继续运行其它任务」（设置页·功能）：
         * 开 = 单个任务失败只记汇总、跑完队列（收尾项如「关闭游戏」照常执行）；
         * 关 = 首个失败立即中止，不再执行后面的任务。虚拟屏死亡始终中止（操作错屏）。
         * 老存档缺字段默认关（用户拍板：默认失败即中止）。
         */
        val continueOnFail: Boolean = false
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 读存档；没有存档（首次使用）/ 版本不认识 / 损坏 → null，宿主回退清单默认队列。
     *  后两种不是正常态——损坏回退之后用户一勾选就会把默认态覆盖回磁盘（「配置突然丢失」
     *  的真实成因之一），必须计入历史留痕，否则第二天回查无线索。 */
    fun load(ctx: Context): State? {
        return try {
            val raw = prefs(ctx).getString(KEY, null) ?: return null
            val root = JSONObject(raw)
            when (root.optInt("schema", 0)) {
                SCHEMA -> parse(root)
                1 -> migrateV1(root)
                else -> {
                    HistoryStore.appendError(ctx, "配置存档版本不认识（schema=${root.optInt("schema", 0)}），已按无存档处理")
                    null
                }
            }
        } catch (e: Throwable) {
            HistoryStore.appendError(ctx, "配置存档解析失败（可能损坏：${e.javaClass.simpleName}），已按无存档处理，再勾选任务将以默认队列覆盖")
            null
        }
    }

    /**
     * 写盘必须 commit() 同步落盘，不能用 apply()——apply 只把写盘任务排进后台队列，
     * 保存后进程若被 LMKD 杀掉（保存后立即锁屏/切走正是常见操作），写入整体丢失，
     * 表现为「新建的配置过几天消失」（反馈实锤；ScheduleStore 2026-10-10 同坑同修法）。
     * 存档是单 key 一段 JSON（几 KB~几十 KB），主线程 commit 开销 <5ms，无性能顾虑。
     *
     * 返回 commit 的落盘结果：commit 写失败（磁盘水位/IO 异常）**不抛异常只返回 false**，
     * 调用方必须检查并让用户可见——静默失败正是「配置消失」难以定位的原因。
     */
    fun save(ctx: Context, state: State): Boolean = try {
        // ★ 滚动备份（2026-12-22 加，配代肝/测试配置丢失的排查）：每次落盘前把上一次的
        // 存档 XML 快照到 bak1，旧 bak1→bak2、bak2→bak3。任何一次「State 缩水写入」
        // （如本例：三配置变一配置）都能从备份里找回上一份完整存档。
        runCatching {
            val dir = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).let {
                File(ctx.applicationInfo.dataDir, "shared_prefs")
            }
            val cur = File(dir, "$PREF.xml")
            if (cur.isFile) {
                val bak3 = File(dir, "$PREF.bak3.xml")
                if (bak3.isFile) bak3.delete()
                File(dir, "$PREF.bak2.xml").renameTo(bak3)
                File(dir, "$PREF.bak1.xml").renameTo(File(dir, "$PREF.bak2.xml"))
                cur.copyTo(File(dir, "$PREF.bak1.xml"), overwrite = true)
            }
        }
        prefs(ctx).edit().putString(KEY, toJson(state).toString()).commit().also { ok ->
            // 计入跨会话历史（日志页内存态重启即清）：失败时「第二天回查无线索」
            if (!ok) HistoryStore.appendError(ctx, "配置存档写入失败（磁盘水位或 IO 异常？），当次修改未保存")
        }
    } catch (e: Throwable) {
        // 存档失败不打断使用；失败经由返回值上报给调用方提示用户
        HistoryStore.appendError(ctx, "配置存档写入异常（${e.javaClass.simpleName}），当次修改未保存")
        false
    }

    /** 备份快照（bak1 最新 → bak3 最旧）：返回 (文件名, xml 原文, 最后写入时间) */
    fun backups(ctx: Context): List<Triple<String, String, java.util.Date>> {
        val dir = File(ctx.applicationInfo.dataDir, "shared_prefs")
        val out = ArrayList<Triple<String, String, java.util.Date>>()
        for (i in 1..3) {
            val f = File(dir, "$PREF.bak$i.xml")
            if (!f.isFile) continue
            runCatching {
                val state = f.readText()
                val m = Regex("<string name=\"state\">([^<]+)</string>").find(state)
                val xml = m?.groupValues?.get(1)?.replace("&quot;", "\"")?.replace("&amp;", "&") ?: ""
                out.add(Triple("bak$i", xml, java.util.Date(f.lastModified())))
            }
        }
        return out
    }

    /** 从备份恢复：整份 XML 写回主存档（覆盖当前），返回是否成功 */
    fun restoreBackup(ctx: Context, bakName: String): Boolean = runCatching {
        val f = File(ctx.applicationInfo.dataDir, "shared_prefs/$bakName.xml")
        val xml = f.readText()
        prefs(ctx).edit().putString(KEY, xml).commit()
    }.getOrDefault(false)

    fun clear(ctx: Context) {
        try {
            prefs(ctx).edit().remove(KEY).commit()
        } catch (e: Throwable) {
        }
    }

    // ==================================================================
    // JSON 读写
    // ==================================================================

    private fun parse(root: JSONObject): State {
        val profiles = ArrayList<Profile>()
        root.optJSONArray("profiles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "")
                if (name.isBlank()) continue
                profiles.add(
                    Profile(
                        name,
                        parseList(o.optJSONArray("main")),
                        toStringSet(o.optJSONArray("dismissed"))
                    )
                )
            }
        }
        return State(
            pack = root.optString("pack", ""),
            manifestVersion = root.optString("manifestVersion", ""),
            active = root.optString("active", ""),
            profiles = profiles,
            tools = parseList(root.optJSONArray("tools")),
            tab = root.optString("tab", "oneclick"),
            mute = root.optBoolean("mute", false),
            closeAfter = root.optBoolean("closeAfter", false),
            home = toMap(root.optJSONObject("home")),
            pipOn = root.optBoolean("pipOn", false),
            autoMute = root.optBoolean("autoMute", false),
            continueOnFail = root.optBoolean("continueOnFail", false)
        )
    }

    /** schema 1（单份队列存档）→ 一个名为「默认」的配置，已装机的老用户升级不丢编辑 */
    private fun migrateV1(root: JSONObject) = State(
        pack = root.optString("pack", ""),
        manifestVersion = root.optString("manifestVersion", ""),
        active = MIGRATED_NAME,
        profiles = listOf(Profile(MIGRATED_NAME, parseList(root.optJSONArray("main")))),
        tools = parseList(root.optJSONArray("tools")),
        tab = if (root.optBoolean("tabTools", false)) "tools" else "oneclick",
        mute = root.optBoolean("mute", false),
        closeAfter = root.optBoolean("closeAfter", false),
        continueOnFail = false
    )

    private fun parseList(arr: JSONArray?): List<SavedTask> {
        if (arr == null) return emptyList()
        val out = ArrayList<SavedTask>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "")
            if (name.isBlank()) continue
            out.add(
                SavedTask(
                    name = name,
                    entry = o.optString("entry", name),
                    enabled = o.optBoolean("enabled", true),
                    caseOf = toMap(o.optJSONObject("case")),
                    inputOf = toMap(o.optJSONObject("input"))
                )
            )
        }
        return out
    }

    private fun toMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = HashMap<String, String>()
        for (k in obj.keys()) out[k] = obj.optString(k, "")
        return out
    }

    private fun toStringSet(arr: JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun setJson(m: Set<String>) = JSONArray().apply {
        m.forEach { put(it) }
    }

    private fun toJson(state: State) = JSONObject().apply {
        put("schema", SCHEMA)
        put("pack", state.pack)
        put("manifestVersion", state.manifestVersion)
        put("active", state.active)
        put("tab", state.tab)
        put("mute", state.mute)
        put("closeAfter", state.closeAfter)
        put("autoMute", state.autoMute)
        put("pipOn", state.pipOn)
        put("continueOnFail", state.continueOnFail)
        put("profiles", JSONArray().apply {
            state.profiles.forEach { p ->
                put(JSONObject().apply {
                    put("name", p.name)
                    put("main", listJson(p.main))
                    if (p.dismissed.isNotEmpty()) put("dismissed", setJson(p.dismissed))
                })
            }
        })
        put("tools", listJson(state.tools))
        if (state.home.isNotEmpty()) put("home", mapJson(state.home))
    }

    private fun listJson(list: List<SavedTask>) = JSONArray().apply {
        list.forEach { t ->
            put(JSONObject().apply {
                put("name", t.name)
                put("entry", t.entry)
                put("enabled", t.enabled)
                if (t.caseOf.isNotEmpty()) put("case", mapJson(t.caseOf))
                if (t.inputOf.isNotEmpty()) put("input", mapJson(t.inputOf))
            })
        }
    }

    private fun mapJson(m: Map<String, String>) = JSONObject().apply {
        m.forEach { (k, v) -> put(k, v) }
    }
}
