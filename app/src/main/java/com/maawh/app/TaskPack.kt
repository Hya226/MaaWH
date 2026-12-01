package com.maawh.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 任务包清单（interface.json）加载与参数化。
 *
 * 对标 MaaFramework ProjectInterface v2 与 MWA/MaaEnd 的做法：
 *  - 任务清单（task[]）声明 entry / option，宿主据此渲染队列与编辑面板，不再硬编码任务名
 *  - 参数（option）用 cases + pipeline_override 表达，选中值直接生成引擎的 pipeline_override
 *  - input 类型用 {占位符} 模板替换，避免宿主复制模板文件这类 hack
 *
 * 只实现本项目实际用到的子集：select / switch / input / record 四种 option
 * （record = 【OCR记录】的输出声明，不是可编辑参数）。
 */
object TaskPack {

    /**
     * 将 APK 内置任务包（assets/whmx）释放到内部存储 files/taskpacks/whmx。
     *  - 首次安装：全量释放
     *  - version.txt 与内置版本不同（覆盖安装了新版 APK）：全量释放，内置版
     *    覆盖手机上的 pipeline（含 vf_*.json）——发新包即任务更新，旧版流程
     *    不再保留（2026-09-25 改：原先「手机上的 vf_ 优先」只对开发者手机成立；
     *    最终用户手机上的 vf_ 全是旧包释放的，盖回机制会让新版任务永远装不上）。
     *    开发者手机的编辑器流程源头在 E:\MaaWH Studio\flows\*.flow.json，经
     *    whmx/ 随打包同步进 assets，覆盖不会丢数据；
     *    interface.json 仍做合并：手机版独有的 task/option 条目（编辑器
     *    register_on_phone 注册的）保留追加，同名条目以内置（新版）版为准
     *  - 版本相同：直接跳过（启动零开销）
     * 返回是否发生了释放。version.txt 在全部文件拷贝完成后才写入，中途失败下次会重试。
     */
    fun ensureBundledTaskpack(ctx: android.content.Context): Boolean {
        val assetsVer = try {
            ctx.assets.open("whmx/version.txt").bufferedReader().use { it.readText().trim() }
        } catch (e: Exception) {
            return false   // APK 未内置任务包
        }
        val dest = File(ctx.filesDir, "taskpacks/whmx")
        val marker = File(dest, "version.txt")
        if (marker.exists() && marker.readText().trim() == assetsVer) return false

        // 只备份手机版清单（编辑器注册的独有条目靠合并保留）；pipeline 直接随全量释放更新
        val backup = File(ctx.filesDir, "taskpacks/_vf_backup")
        backup.deleteRecursively()
        backup.mkdirs()
        val oldInterface = File(dest, "interface.json")
        if (oldInterface.exists()) oldInterface.copyTo(File(backup, "interface.json"), overwrite = true)

        dest.deleteRecursively()
        dest.mkdirs()
        copyAssetsDir(ctx, "whmx", dest)

        File(backup, "interface.json").takeIf { it.exists() }?.let {
            mergeInterface(File(dest, "interface.json"), it)
        }
        backup.deleteRecursively()
        marker.writeText(assetsVer)
        return true
    }

    /**
     * 清单合并：current（刚释放的内置版）为基准，把 old（手机旧版，编辑器同步的）里
     * 独有的 task（按 name）/ option（按 key）条目追加进来；同名条目以内置版为准。
     * 内置版顶层的 "removed": [名字...] 是显式退役名单——命中名单的 old 条目不追加
     * （否则取消注册的任务会被旧清单合并复活，退役形同虚设）；名单只挡合并，
     * 不影响内置版自己声明的同名条目（将来恢复注册直接加回 task/option 即可）。
     * 合并失败保留内置原版，不影响释放流程。
     */
    private fun mergeInterface(current: File, old: File) {
        try {
            val cur = JSONObject(current.readText(Charsets.UTF_8))
            val prev = JSONObject(old.readText(Charsets.UTF_8))
            val removed = HashSet<String>()
            val removedArr = cur.optJSONArray("removed")
            if (removedArr != null) {
                for (i in 0 until removedArr.length()) removed.add(removedArr.optString(i))
            }
            val curTask = cur.optJSONArray("task") ?: JSONArray()
            val names = HashSet<String>()
            for (i in 0 until curTask.length()) names.add(curTask.getJSONObject(i).optString("name"))
            val oldTask = prev.optJSONArray("task") ?: JSONArray()
            for (i in 0 until oldTask.length()) {
                val t = oldTask.getJSONObject(i)
                val n = t.optString("name")
                if (n !in names && n !in removed) curTask.put(t)
            }
            cur.put("task", curTask)
            val curOpt = cur.optJSONObject("option") ?: JSONObject()
            val oldOpt = prev.optJSONObject("option") ?: JSONObject()
            for (key in oldOpt.keys()) {
                if (!curOpt.has(key) && key !in removed) curOpt.put(key, oldOpt.getJSONObject(key))
            }
            cur.put("option", curOpt)
            current.writeText(cur.toString(2))
        } catch (e: Throwable) {
            // 清单损坏等异常：放弃合并，内置版兜底
        }
    }

    private fun copyAssetsDir(ctx: android.content.Context, assetsPath: String, destDir: File) {
        for (child in ctx.assets.list(assetsPath) ?: return) {
            val childPath = "$assetsPath/$child"
            val isDir = (ctx.assets.list(childPath) ?: emptyArray()).isNotEmpty()
            if (isDir) {
                copyAssetsDir(ctx, childPath, File(destDir, child))   // 保留子目录结构
            } else {
                if (childPath.endsWith("version.txt")) return          // 完成标记最后写
                destDir.mkdirs()
                ctx.assets.open(childPath).use { input ->
                    File(destDir, child).outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }


    /** 一个任务的声明 */
    data class TaskDef(
        val name: String,
        val label: String,
        val entry: String,
        val group: List<String> = emptyList(),
        val options: List<String> = emptyList(),
        val defaultCheck: Boolean = false,
        val description: String = ""
    )

    /** 一个 option 的声明 */
    data class OptionDef(
        val key: String,
        val type: String,          // select | switch | input | record
        val label: String,
        val defaultCase: String,
        val cases: List<CaseDef> = emptyList(),
        val inputs: List<InputDef> = emptyList(),
        /** input 类型的模板 override（含 {占位符}）；record 类型 = 记录节点生成名 → {} */
        val pipelineOverride: JSONObject? = null
    )

    data class CaseDef(val name: String, val label: String, val override: JSONObject?)

    data class InputDef(
        val name: String,
        val label: String,
        val default: String,
        val pipelineType: String = "string",
        val verify: String? = null,
        val patternMsg: String? = null
    )

    /** 一个任务包的完整清单 */
    class Manifest(
        val name: String,
        val label: String,
        val version: String,
        val tasks: List<TaskDef>,
        val options: Map<String, OptionDef>
    ) {
        fun option(key: String): OptionDef? = options[key]

        /**
         * OCR记录（type=record）参数的「节点生成名 → 参数名」映射（全包并集，节点名
         * 全局唯一所以不区分任务）。引擎的识别成功事件里只有节点名，App 靠这张表
         * 把识别到的文本归属到参数名。循环体里的记录节点只有展开份名
         * （VF_x_03_L2_Hit…），查询方负责剥 _L<k> 后缀。不是输入参数：
         * buildOverride 不消费它，编辑面板只渲染只读说明。
         */
        val recordVars: Map<String, String> = options.values
            .filter { it.type == "record" }
            .flatMap { o ->
                (o.pipelineOverride ?: JSONObject()).keys().asSequence()
                    .filter { it.isNotBlank() }
                    .map { it to o.label }
            }
            .toMap()
    }

    /** 解析 interface.json；失败返回 null（宿主回退到内置默认清单） */
    fun load(bundleDir: File): Manifest? = try {
        val f = File(bundleDir, "interface.json")
        if (!f.exists()) null
        else parse(JSONObject(f.readText(Charsets.UTF_8)))
    } catch (e: Throwable) {
        null
    }

    private fun parse(root: JSONObject): Manifest {
        val tasks = ArrayList<TaskDef>()
        root.optJSONArray("task")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                tasks.add(
                    TaskDef(
                        name = t.getString("name"),
                        label = t.optString("label", t.getString("name")),
                        entry = t.getString("entry"),
                        group = t.optJSONArray("group").toStringList(),
                        options = t.optJSONArray("option").toStringList(),
                        defaultCheck = t.optBoolean("default_check", false),
                        description = t.optString("description", "")
                    )
                )
            }
        }
        val options = LinkedHashMap<String, OptionDef>()
        root.optJSONObject("option")?.let { obj ->
            for (key in obj.keys()) {
                val o = obj.getJSONObject(key)
                val cases = ArrayList<CaseDef>()
                o.optJSONArray("cases")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val c = arr.getJSONObject(i)
                        cases.add(
                            CaseDef(
                                name = c.getString("name"),
                                label = c.optString("label", c.getString("name")),
                                override = c.optJSONObject("pipeline_override")
                            )
                        )
                    }
                }
                val inputs = ArrayList<InputDef>()
                o.optJSONArray("inputs")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val v = arr.getJSONObject(i)
                        inputs.add(
                            InputDef(
                                name = v.getString("name"),
                                label = v.optString("label", v.getString("name")),
                                default = v.optString("default", ""),
                                pipelineType = v.optString("pipeline_type", "string"),
                                verify = v.optString("verify").ifBlank { null },
                                patternMsg = v.optString("pattern_msg").ifBlank { null }
                            )
                        )
                    }
                }
                options[key] = OptionDef(
                    key = key,
                    type = o.optString("type", "select"),
                    label = o.optString("label", key),
                    defaultCase = o.optString("default_case", cases.firstOrNull()?.name ?: ""),
                    cases = cases,
                    inputs = inputs,
                    pipelineOverride = o.optJSONObject("pipeline_override")
                )
            }
        }
        return Manifest(
            name = root.optString("name", "whmx"),
            label = root.optString("label", "物华弥新"),
            version = root.optString("version", ""),
            tasks = tasks,
            options = options
        )
    }

    // ==================================================================
    // 参数 → pipeline_override
    // ==================================================================

    /** 用户在某个任务上的参数取值：option key → 选中 case 名（select/switch）或输入值（input 字段名→值） */
    class Selection {
        val caseOf = HashMap<String, String>()
        val inputOf = HashMap<String, String>()

        fun get(key: String, def: String): String = caseOf[key] ?: def
        fun input(key: String, def: String): String = inputOf[key] ?: def
    }

    /**
     * 把某个任务的参数选择合并成一份 pipeline_override JSON 字符串。
     * 多个 option 的 override 按声明顺序深合并（后者覆盖前者同名字段）。
     */
    fun buildOverride(manifest: Manifest, task: TaskDef, sel: Selection): String {
        val merged = JSONObject()
        for (key in task.options) {
            val opt = manifest.option(key) ?: continue
            when (opt.type) {
                // chip = select 的点击态渲染变体（case 选择语义完全同构，如启动任务的「包体」）
                "select", "switch", "chip" -> {
                    val chosen = sel.get(key, opt.defaultCase)
                    // 用户选过/存档恢复的 case 名可能已随任务包升级失效：
                    // 回退到 default_case，否则该 option 的参数会静默丢失
                    val case = opt.cases.firstOrNull { it.name == chosen }
                        ?: opt.cases.firstOrNull { it.name == opt.defaultCase }
                        ?: continue
                    case.override?.let { deepMerge(merged, it) }
                }
                "input" -> {
                    val tpl = opt.pipelineOverride ?: continue
                    // 用输入值替换 {占位符}，并按 pipeline_type 转换类型
                    val substituted = substitute(tpl, opt, sel)
                    deepMerge(merged, substituted)
                }
            }
        }
        return if (merged.length() == 0) "{}" else merged.toString()
    }

    /** 把模板里的 {名称} 替换为输入值，并按 pipeline_type 转成 int/bool */
    private fun substitute(tpl: JSONObject, opt: OptionDef, sel: Selection): JSONObject {
        val out = JSONObject()
        for (key in tpl.keys()) {
            val node = tpl.getJSONObject(key)
            val newNode = JSONObject()
            for (field in node.keys()) {
                val raw = node.get(field)
                if (raw is String && raw.contains("{")) {
                    newNode.put(field, renderValue(raw, opt, sel))
                } else {
                    newNode.put(field, raw)
                }
            }
            out.put(key, newNode)
        }
        return out
    }

    /** 渲染单个值：整串就是一个占位符时按类型转换，否则做字符串拼接 */
    private fun renderValue(template: String, opt: OptionDef, sel: Selection): Any {
        val full = Regex("^\\{(.+)\\}$").find(template)
        if (full != null) {
            val fieldName = full.groupValues[1]
            val def = opt.inputs.firstOrNull { it.name == fieldName }
            val value = sel.input(fieldName, def?.default ?: "")
            return when (def?.pipelineType) {
                "int" -> value.toIntOrNull() ?: 0
                "bool" -> value.toBoolean()
                else -> value
            }
        }
        // 混合文本：只做字符串替换
        var s = template
        for (inp in opt.inputs) {
            s = s.replace("{${inp.name}}", sel.input(inp.name, inp.default))
        }
        return s
    }

    /** 深合并：src 的字段覆盖 dst 同名字段（对象递归合并，其他类型直接覆盖） */
    private fun deepMerge(dst: JSONObject, src: JSONObject) {
        for (key in src.keys()) {
            val sv = src.get(key)
            val dv = dst.opt(key)
            if (sv is JSONObject && dv is JSONObject) deepMerge(dv, sv)
            else dst.put(key, sv)
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).map { optString(it) }
    }
}
