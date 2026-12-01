package com.wordbook.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/** 生词本本地数据库：words（含复习调度字段）+ review_records（学习日志） */
class WordDb(context: Context) : SQLiteOpenHelper(context, "wordbook.db", null, DB_VERSION) {

    companion object {
        // v3：掌握度简化为两级（陌生/已掌握），迁移时将旧"模糊"归入"陌生"
        // v4：新增 verified 列（有道释义核实标记，一键复核只扫未核实词）
        // v5：新增 recog_feedback（smart 候选采纳/丢弃反馈）与 smart_strategy（AI 自维护策略卡）
        // v6：新增 prompt_presets（选词提示词预设）与 word_links（派生/易混/搭配关联词拓展池）
        // v7：按 reps>=MASTERED_REPS 校准历史数据（旧归档线是 interval>=21，会留下一批「连对了 4 次却仍在陌生池」的词）
        internal const val DB_VERSION = 7

        /** 连续答对多少次算「已掌握」（进入熟词巩固）。第 4 次对应间隔 14 天，录入后约第 11 天可达 */
        const val MASTERED_REPS = 4
    }

    data class WordRow(
        val id: Long, val word: String, val phonetic: String, val pos: String,
        val meaning: String, val sentence: String, val source: String,
        val mastery: String, val repetitions: Int, val ease: Double,
        val intervalDays: Double, val dueAt: Long, val lapses: Int, val createdAt: Long,
        val hitCount: Int
    )

    data class LogRow(
        val id: Long, val wordId: Long, val word: String, val mode: String,
        val grade: Int, val createdAt: Long
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE words (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                word TEXT NOT NULL,
                phonetic TEXT DEFAULT '',
                pos TEXT DEFAULT '',
                meaning TEXT DEFAULT '',
                sentence TEXT DEFAULT '',
                source TEXT DEFAULT '',
                mastery TEXT DEFAULT '陌生',
                repetitions INTEGER DEFAULT 0,
                ease REAL DEFAULT 2.5,
                interval_days REAL DEFAULT 0,
                due_at INTEGER DEFAULT 0,
                lapses INTEGER DEFAULT 0,
                created_at INTEGER DEFAULT 0,
                hit_count INTEGER DEFAULT 1,
                verified INTEGER DEFAULT 0
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE review_records (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                word_id INTEGER,
                mode TEXT,
                grade INTEGER,
                created_at INTEGER
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX idx_words_due ON words(due_at)")
        db.execSQL("CREATE INDEX idx_logs_word ON review_records(word_id)")
        db.execSQL(
            """CREATE TABLE recog_feedback (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT,
                word TEXT,
                priority TEXT DEFAULT '',
                reason TEXT DEFAULT '',
                adopted INTEGER DEFAULT 0,
                edited INTEGER DEFAULT 0,
                created_at INTEGER
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE smart_strategy (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                version INTEGER,
                difficulty TEXT,
                prefer TEXT,
                avoid TEXT,
                count_min INTEGER,
                count_max INTEGER,
                notes TEXT,
                active INTEGER DEFAULT 0,
                created_at INTEGER
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX idx_fb_session ON recog_feedback(session_id)")
        db.execSQL("CREATE INDEX idx_fb_word ON recog_feedback(word)")
        // v6：选词提示词预设（内置三套 + 用户自定义）
        db.execSQL(
            """CREATE TABLE prompt_presets (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                text TEXT NOT NULL,
                builtin INTEGER DEFAULT 0,
                active INTEGER DEFAULT 0,
                created_at INTEGER
            )""".trimIndent()
        )
        // v6：关联词拓展池（派生/易混/搭配），confirmed=0 待确认，=1 已收录主库
        db.execSQL(
            """CREATE TABLE word_links (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                word_id INTEGER DEFAULT 0,
                linked TEXT NOT NULL,
                relation TEXT DEFAULT '',
                meaning TEXT DEFAULT '',
                source TEXT DEFAULT 'ai',
                confirmed INTEGER DEFAULT 0,
                verified INTEGER DEFAULT 0,
                created_at INTEGER
            )""".trimIndent()
        )
        seedBuiltinPresets(db)
    }

    /** 内置三套选词侧重预设（新安装直接写入；升级迁移在 onUpgrade 里补种子） */
    private fun seedBuiltinPresets(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        val builtins = listOf(
            "多收录" to "这篇文章我很多词都不认识，请适当多收录一些有学习价值的词，选词数量可偏上限。",
            "圈画优先" to "这篇里我用笔圈出或划线的词通常就是不认识的词，请优先按我的圈画标记选词，圈画明确指向的词优先收录。",
            "精挑少收" to "只挑最重点、最值得背的难词和熟词僻义，过于基础的词和边缘冷僻词不用收，少而精。"
        )
        builtins.forEach { (name, text) ->
            db.execSQL(
                "INSERT INTO prompt_presets(name,text,builtin,active,created_at) VALUES(?,?,1,0,?)",
                arrayOf(name, text, now.toString())
            )
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // v1 → v2：增加录入次数统计列
            db.execSQL("ALTER TABLE words ADD COLUMN hit_count INTEGER DEFAULT 1")
        }
        if (oldVersion < 3) {
            // v2 → v3：掌握度简化为两级，旧"模糊"归入"陌生"
            db.execSQL("UPDATE words SET mastery='陌生' WHERE mastery='模糊'")
        }
        if (oldVersion < 4) {
            // v3 → v4：新增有道核实标记列（已核实词不再参与一键复核）
            db.execSQL("ALTER TABLE words ADD COLUMN verified INTEGER DEFAULT 0")
        }
        if (oldVersion < 5) {
            // v4 → v5：反馈表与策略卡表（新安装已在 onCreate 建表）
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS recog_feedback (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT, word TEXT, priority TEXT DEFAULT '', reason TEXT DEFAULT '',
                    adopted INTEGER DEFAULT 0, edited INTEGER DEFAULT 0, created_at INTEGER
                )""".trimIndent()
            )
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS smart_strategy (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    version INTEGER, difficulty TEXT, prefer TEXT, avoid TEXT,
                    count_min INTEGER, count_max INTEGER, notes TEXT,
                    active INTEGER DEFAULT 0, created_at INTEGER
                )""".trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_fb_session ON recog_feedback(session_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_fb_word ON recog_feedback(word)")
        }
        if (oldVersion < 6) {
            // v5 → v6：提示词预设表 + 关联词拓展池表，并补内置预设种子
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS prompt_presets (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL, text TEXT NOT NULL,
                    builtin INTEGER DEFAULT 0, active INTEGER DEFAULT 0, created_at INTEGER
                )""".trimIndent()
            )
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS word_links (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    word_id INTEGER DEFAULT 0, linked TEXT NOT NULL,
                    relation TEXT DEFAULT '', meaning TEXT DEFAULT '', source TEXT DEFAULT 'ai',
                    confirmed INTEGER DEFAULT 0, verified INTEGER DEFAULT 0, created_at INTEGER
                )""".trimIndent()
            )
            val cnt = db.rawQuery("SELECT COUNT(*) FROM prompt_presets", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (cnt == 0) seedBuiltinPresets(db)
        }
        if (oldVersion < 7) {
            // v6 → v7：校准历史数据。v1.0.37 及以前的归档线是「间隔 >= 21 天」，而连对 4 次的间隔只有 14 天，
            // 于是这批词一直卡在陌生池里：词卡显示「连对 4/4」却仍被当成到期词拉出来复习（用户实际遇到的情况）。
            // 这里把真正连对满 MASTERED_REPS 次的陌生词一次性归档。
            // interval_days >= 7 用来排除「从熟词巩固降回活跃池」的词——那条路径会把 interval 置 0，
            // 若一并拉回熟词区，用户会觉得自己手动降回的词被偷偷改了回去。
            val now = System.currentTimeMillis()
            db.execSQL(
                "UPDATE words SET mastery='已掌握', interval_days=21.0, due_at=$now " +
                    "WHERE mastery='陌生' AND repetitions >= $MASTERED_REPS AND interval_days >= 7"
            )
        }
    }

    // ================= 生词 CRUD =================

    fun listWords(filter: JSONObject?): JSONArray {
        val q = filter?.optString("q") ?: ""
        val mastery = filter?.optString("mastery") ?: ""
        val sb = StringBuilder("SELECT * FROM words WHERE 1=1")
        val args = ArrayList<String>()
        if (q.isNotEmpty()) {
            sb.append(" AND (word LIKE ? OR meaning LIKE ?)")
            val like = "%$q%"
            args.add(like); args.add(like)
        }
        if (mastery.isNotEmpty() && mastery != "全部") {
            sb.append(" AND mastery = ?")
            args.add(mastery)
        }
        sb.append(" ORDER BY created_at DESC")
        val arr = JSONArray()
        val c = readableDatabase.rawQuery(sb.toString(), args.toTypedArray())
        while (c.moveToNext()) arr.put(toJson(c))
        c.close()
        return arr
    }

    /**
     * 保存生词：同一单词（不区分大小写）已存在时，不新建记录，录入次数 +1；
     * 不存在时插入新记录。返回记录 id。
     */
    fun saveWord(json: JSONObject): Long {
        val db = writableDatabase
        val id = if (json.has("id")) json.optLong("id") else 0L
        if (id > 0) {
            // 编辑已有记录
            val cv = ContentValues().apply {
                put("word", json.optString("word"))
                put("phonetic", json.optString("phonetic"))
                put("pos", json.optString("pos"))
                put("meaning", json.optString("meaning"))
                put("sentence", json.optString("sentence"))
                put("source", json.optString("source"))
                if (json.has("mastery")) put("mastery", json.optString("mastery"))
            }
            db.update("words", cv, "id=?", arrayOf(id.toString()))
            return id
        }

        // 新增：按单词查重（不区分大小写）
        val word = json.optString("word").trim()
        val c = db.rawQuery("SELECT id FROM words WHERE word = ? COLLATE NOCASE", arrayOf(word))
        val exists = c.moveToFirst()
        val existId = if (exists) c.getLong(0) else 0L
        c.close()
        if (exists) {
            db.execSQL("UPDATE words SET hit_count = hit_count + 1 WHERE id = ?", arrayOf(existId))
            return existId
        }

        val cv = ContentValues().apply {
            put("word", word)
            put("phonetic", json.optString("phonetic"))
            put("pos", json.optString("pos"))
            put("meaning", json.optString("meaning"))
            put("sentence", json.optString("sentence"))
            put("source", json.optString("source"))
            put("mastery", json.optString("mastery", "陌生"))
            put("ease", 2.5)
            put("created_at", System.currentTimeMillis())
            put("due_at", System.currentTimeMillis())
            put("hit_count", 1)
            put("verified", 0)
        }
        return db.insert("words", null, cv)
    }

    fun deleteWord(id: Long) {
        writableDatabase.delete("words", "id=?", arrayOf(id.toString()))
        writableDatabase.delete("review_records", "word_id=?", arrayOf(id.toString()))
        // 连带清掉该词的关联词记录，否则删除后候选会成为指向不存在词的孤儿，仍留在拓展池里
        writableDatabase.delete("word_links", "word_id=?", arrayOf(id.toString()))
    }

    /** 未核实词列表（一键复核只用它）：verified=0 的词 */
    fun listUnverified(): JSONArray {
        val arr = JSONArray()
        val c = readableDatabase.rawQuery(
            "SELECT * FROM words WHERE verified=0 ORDER BY created_at DESC", null
        )
        while (c.moveToNext()) arr.put(toJson(c))
        c.close()
        return arr
    }

    /** 标记某词为已核实（有道释义已核对或用户确认跳过） */
    fun markVerified(id: Long) {
        writableDatabase.execSQL("UPDATE words SET verified=1 WHERE id=?", arrayOf(id.toString()))
    }

    fun setMastery(id: Long, mastery: String) {
        val cv = ContentValues().apply {
            put("mastery", mastery)
            // 人工标记掌握时重置复习曲线
            if (mastery == "已掌握") { put("interval_days", 21.0); put("due_at", System.currentTimeMillis()) }
            if (mastery == "陌生") {
                put("interval_days", 0.0)
                put("due_at", System.currentTimeMillis())
                // 降回活跃池 = 重新开始学：连对计数必须清零，
                // 否则「熟词巩固里点不熟」的词还留着 4/5 次的记录，下次答对一次就又归档，等于跳过了 4 连对
                put("repetitions", 0)
            }
        }
        writableDatabase.update("words", cv, "id=?", arrayOf(id.toString()))
    }

    // ================= 复习调度（SM-2 简化版） =================

    fun getDueReviews(limit: Int): JSONArray {
        val now = System.currentTimeMillis()
        val arr = JSONArray()
        // 到期队列只取活跃（陌生）词；已掌握的归档熟词不做到期调度，由归档复习随机循环抽取
        val c = readableDatabase.rawQuery(
            """SELECT * FROM words WHERE mastery='陌生' AND due_at <= ?
              ORDER BY (hit_count + COALESCE((
                  SELECT COUNT(*) FROM review_records rr
                  WHERE rr.word_id = words.id AND rr.grade = 0
                ), 0)) DESC, due_at ASC LIMIT ?""",
            arrayOf(now.toString(), limit.toString())
        )
        while (c.moveToNext()) arr.put(toJson(c))
        c.close()
        return arr
    }

    /** 归档熟词池（已掌握）：供归档复习随机/循环抽看，不做到期日与强间隔 */
    fun listArchived(): JSONArray {
        val arr = JSONArray()
        val c = readableDatabase.rawQuery(
            "SELECT * FROM words WHERE mastery='已掌握' ORDER BY RANDOM()", null
        )
        while (c.moveToNext()) arr.put(toJson(c))
        c.close()
        return arr
    }

    /** 提交一次复习作答，按 SM-2（温和间隔版）更新调度，写日志。grade: 0-5 */
    fun submitReview(wordId: Long, grade: Int, mode: String): JSONObject {
        val db = writableDatabase
        val q = grade.coerceIn(0, 5)
        val out = JSONObject()

        val c = db.rawQuery("SELECT * FROM words WHERE id=?", arrayOf(wordId.toString()))
        if (!c.moveToFirst()) { c.close(); out.put("ok", false); return out }
        val row = fromCursor(c)
        c.close()

        var reps = row.repetitions
        var ease = row.ease
        var interval = row.intervalDays
        var lapses = row.lapses

        if (q >= 3) {
            reps += 1
            // 温和间隔序列：1→3→7→14→30 天，之后按 ease 缓增并封顶 45 天，
            // 避免间隔暴涨导致词很快从复习队列消失
            interval = when (reps) {
                1 -> 1.0
                2 -> 3.0
                3 -> 7.0
                4 -> 14.0
                5 -> 30.0
                else -> Math.min(45.0, Math.round(interval * ease).toDouble().coerceAtLeast(30.0))
            }
        } else {
            reps = 0
            interval = 1.0
            lapses += 1
        }
        ease = (ease + (0.1 - (5 - q) * (0.08 + (5 - q) * 0.02))).coerceAtLeast(1.3)
        // 掌握度：忘记一律降回「陌生」重新学；连续答对 4 次（间隔已累计到 14 天）或原本已掌握 → 「已掌握」
        val mastery = when {
            q < 3 -> "陌生"
            row.mastery == "已掌握" || reps >= MASTERED_REPS -> "已掌握"
            else -> "陌生"
        }
        // 已掌握词保底间隔：至少 21 天回来复习一次，避免永久消失
        val finalInterval = if (mastery == "已掌握" && interval < 21.0) 21.0 else interval
        val finalDueAt = System.currentTimeMillis() + (finalInterval * 86400000L).toLong()

        db.execSQL(
            "UPDATE words SET repetitions=?, ease=?, interval_days=?, due_at=?, lapses=?, mastery=? WHERE id=?",
            arrayOf(reps, ease, finalInterval, finalDueAt, lapses, mastery, wordId)
        )
        db.execSQL(
            "INSERT INTO review_records(word_id, mode, grade, created_at) VALUES(?,?,?,?)",
            arrayOf(wordId, mode, q, System.currentTimeMillis())
        )

        out.put("ok", true); out.put("due_at", finalDueAt)
        out.put("interval_days", finalInterval); out.put("ease", ease); out.put("mastery", mastery)
        return out
    }

    // ================= Smart 反馈与策略卡（v5） =================

    /** 批量记录一次识别会话的候选词反馈：[{session_id, word, priority, reason, adopted, edited}] */
    fun recordFeedback(arr: JSONArray): Int {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        var n = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val cv = ContentValues().apply {
                put("session_id", o.optString("session_id"))
                put("word", o.optString("word").trim())
                put("priority", o.optString("priority"))
                put("reason", o.optString("reason"))
                put("adopted", if (o.optInt("adopted") == 1) 1 else 0)
                put("edited", if (o.optInt("edited") == 1) 1 else 0)
                put("created_at", now)
            }
            if (db.insert("recog_feedback", null, cv) > 0) n++
        }
        return n
    }

    /** 已积累的识别会话数（distinct session_id） */
    fun feedbackSessionCount(): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(DISTINCT session_id) FROM recog_feedback", null)
        val v = if (c.moveToFirst()) c.getInt(0) else 0
        c.close()
        return v
    }

    /** 最近一次策略卡生成时间（无则 0） */
    fun lastStrategyAt(): Long {
        val c = readableDatabase.rawQuery("SELECT COALESCE(MAX(created_at),0) FROM smart_strategy", null)
        val v = if (c.moveToFirst()) c.getLong(0) else 0L
        c.close()
        return v
    }

    /**
     * 聚合反馈事实清单（本地计算，不调 AI），给策略总结当输入。
     * 含总体计数、按 priority 采纳率、被删/被采纳词、反复出现的词。
     */
    fun buildFeedbackDigest(): JSONObject {
        val out = JSONObject()
        val c = readableDatabase.rawQuery(
            "SELECT word, priority, reason, adopted, edited FROM recog_feedback ORDER BY created_at", null
        )
        var total = 0; var adopted = 0; var edited = 0
        val pri = LinkedHashMap<String, IntArray>() // priority -> [adopted, total]
        val rejectedWords = JSONArray()
        val keptWords = JSONArray()
        val perWord = LinkedHashMap<String, IntArray>() // word -> [adopted, total]
        while (c.moveToNext()) {
            total++
            val isAdopted = c.getInt(3) == 1
            val isEdited = c.getInt(4) == 1
            val word = c.getString(0) ?: ""
            val p = c.getString(1) ?: ""
            val reason = c.getString(2) ?: ""
            if (isAdopted) adopted++
            if (isEdited) edited++
            val pa = pri.getOrPut(p.ifEmpty { "未标注" }) { IntArray(2) }
            pa[1]++; if (isAdopted) pa[0]++
            val pw = perWord.getOrPut(word.lowercase()) { IntArray(2) }
            pw[1]++; if (isAdopted) pw[0]++
            val item = JSONObject().put("word", word).put("priority", p).put("reason", reason)
            if (isAdopted) keptWords.put(item) else rejectedWords.put(item)
        }
        c.close()

        val priArr = JSONArray()
        pri.forEach { (k, v) ->
            priArr.put(JSONObject().put("priority", k).put("adopted", v[0]).put("total", v[1]))
        }
        val repeated = JSONArray()
        perWord.forEach { (k, v) ->
            if (v[1] > 1) repeated.put(
                JSONObject().put("word", k).put("times", v[1]).put("adopted", v[0])
            )
        }
        out.put("total", total)
        out.put("adopted", adopted)
        out.put("rejected", total - adopted)
        out.put("edited", edited)
        out.put("sessions", feedbackSessionCount())
        out.put("byPriority", priArr)
        out.put("rejectedWords", rejectedWords)
        out.put("keptWords", keptWords)
        out.put("repeated", repeated)
        return out
    }

    /** 当前生效策略卡（无则返回 null） */
    fun getActiveStrategy(): JSONObject? {
        val c = readableDatabase.rawQuery(
            "SELECT * FROM smart_strategy WHERE active=1 ORDER BY version DESC LIMIT 1", null
        )
        val o = if (c.moveToFirst()) strategyFromCursor(c) else null
        c.close()
        return o
    }

    /** 存新策略卡：旧策略全部置为非活跃，新卡 active=1 */
    fun saveStrategy(o: JSONObject): Long {
        val db = writableDatabase
        db.execSQL("UPDATE smart_strategy SET active=0")
        val cv = ContentValues().apply {
            put("version", o.optInt("version"))
            put("difficulty", o.optString("difficulty"))
            put("prefer", o.optJSONArray("prefer")?.toString() ?: "[]")
            put("avoid", o.optJSONArray("avoid")?.toString() ?: "[]")
            put("count_min", o.optJSONObject("count")?.optInt("min") ?: 8)
            put("count_max", o.optJSONObject("count")?.optInt("max") ?: 16)
            put("notes", o.optString("notes"))
            put("active", 1)
            put("created_at", System.currentTimeMillis())
        }
        return db.insert("smart_strategy", null, cv)
    }

    /** 重置：停用全部策略卡，回到默认提示词 */
    fun resetStrategy() {
        writableDatabase.execSQL("UPDATE smart_strategy SET active=0")
    }

    private fun strategyFromCursor(c: android.database.Cursor): JSONObject {
        return JSONObject().apply {
            put("version", c.getInt(c.getColumnIndexOrThrow("version")))
            put("difficulty", c.getString(c.getColumnIndexOrThrow("difficulty")) ?: "")
            put("prefer", JSONArray(c.getString(c.getColumnIndexOrThrow("prefer")) ?: "[]"))
            put("avoid", JSONArray(c.getString(c.getColumnIndexOrThrow("avoid")) ?: "[]"))
            put("count", JSONObject().put(
                "min", c.getInt(c.getColumnIndexOrThrow("count_min"))
            ).put("max", c.getInt(c.getColumnIndexOrThrow("count_max"))))
            put("notes", c.getString(c.getColumnIndexOrThrow("notes")) ?: "")
        }
    }

    /** 按词聚合「忘记次数」（review_records 中 grade=0 的条数），返回 word -> count */
    fun forgetCounts(words: List<String>): JSONObject {
        val out = JSONObject()
        if (words.isEmpty()) return out
        val ph = words.joinToString(",") { "?" }
        val c = readableDatabase.rawQuery(
            "SELECT LOWER(w.word), COUNT(*) FROM review_records r " +
                "JOIN words w ON w.id=r.word_id WHERE r.grade=0 AND LOWER(w.word) IN ($ph) GROUP BY LOWER(w.word)",
            words.map { it.lowercase() }.toTypedArray()
        )
        while (c.moveToNext()) out.put(c.getString(0), c.getInt(1))
        c.close()
        return out
    }

    /** 按词取最近一次复习 grade，返回 word -> grade */
    fun lastGrades(words: List<String>): JSONObject {
        val out = JSONObject()
        if (words.isEmpty()) return out
        val ph = words.joinToString(",") { "?" }
        val c = readableDatabase.rawQuery(
            "SELECT LOWER(w.word), r.grade FROM review_records r " +
                "JOIN words w ON w.id=r.word_id WHERE r.id IN (" +
                "SELECT MAX(id) FROM review_records GROUP BY word_id) AND LOWER(w.word) IN ($ph)",
            words.map { it.lowercase() }.toTypedArray()
        )
        while (c.moveToNext()) out.put(c.getString(0), c.getInt(1))
        c.close()
        return out
    }

    // ================= 统计 =================

    fun getStats(): JSONObject {
        val out = JSONObject()
        val db = readableDatabase
        val now = System.currentTimeMillis()
        // 今日口径按本机时区零点切分；原先 now-(now%86400000) 得到的是 UTC 零点，在 UTC+8 会让"今日"从早上 8 点开始
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        val dayStart = cal.timeInMillis
        out.put("total", queryInt(db, "SELECT COUNT(*) FROM words"))
        out.put("total_hits", queryInt(db, "SELECT COALESCE(SUM(hit_count),0) FROM words"))
        out.put("today_new", queryInt(db, "SELECT COUNT(*) FROM words WHERE created_at >= $dayStart"))
        out.put("today_reviewed", queryInt(db, "SELECT COUNT(*) FROM review_records WHERE created_at >= $dayStart"))
        out.put("mastered", queryInt(db, "SELECT COUNT(*) FROM words WHERE mastery='已掌握'"))
        out.put("strange", queryInt(db, "SELECT COUNT(*) FROM words WHERE mastery='陌生'"))
        out.put("due_today", queryInt(db, "SELECT COUNT(*) FROM words WHERE mastery='陌生' AND due_at <= $now"))
        // 差一步成熟词（已连对 MASTERED_REPS-1 次）：让统计页能直接回答「为什么熟词还是 0」
        out.put("near_mastered", queryInt(db, "SELECT COUNT(*) FROM words WHERE mastery='陌生' AND repetitions >= ${MASTERED_REPS - 1}"))
        // 连对次数分布（0/1/2/3，4 次以上已离开陌生池）：用来判断熟练度到底在不在推进
        val repsDist = JSONObject()
        for (i in 0 until MASTERED_REPS) {
            repsDist.put(i.toString(), queryInt(db, "SELECT COUNT(*) FROM words WHERE mastery='陌生' AND repetitions=$i"))
        }
        out.put("reps_dist", repsDist)
        return out
    }

    private fun queryInt(db: SQLiteDatabase, sql: String): Int {
        db.rawQuery(sql, null).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    // ================= 选词提示词预设（v6） =================

    fun listPresets(): JSONArray {
        val arr = JSONArray()
        val c = readableDatabase.rawQuery(
            "SELECT id,name,text,builtin,active FROM prompt_presets ORDER BY builtin DESC, id ASC", null
        )
        while (c.moveToNext()) {
            arr.put(JSONObject().apply {
                put("id", c.getLong(0)); put("name", c.getString(1) ?: "")
                put("text", c.getString(2) ?: ""); put("builtin", c.getInt(3))
                put("active", c.getInt(4))
            })
        }
        c.close()
        return arr
    }

    fun getActivePreset(): JSONObject? {
        val c = readableDatabase.rawQuery(
            "SELECT id,name,text,builtin FROM prompt_presets WHERE active=1 LIMIT 1", null
        )
        val o = if (c.moveToFirst()) JSONObject().apply {
            put("id", c.getLong(0)); put("name", c.getString(1) ?: "")
            put("text", c.getString(2) ?: ""); put("builtin", c.getInt(3))
        } else null
        c.close()
        return o
    }

    /** 保存自定义预设；返回 id。builtin 固定 0。 */
    fun savePreset(json: JSONObject): Long {
        val name = json.optString("name").trim().ifEmpty { "未命名预设" }
        val text = json.optString("text").trim()
        val cv = ContentValues().apply {
            put("name", name); put("text", text); put("builtin", 0)
            put("active", 0); put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("prompt_presets", null, cv)
    }

    fun deletePreset(id: Long) {
        // 内置预设不允许删除
        writableDatabase.delete("prompt_presets", "id=? AND builtin=0", arrayOf(id.toString()))
    }

    /** 覆盖自定义预设正文（内置预设不可改）；返回是否有记录被更新 */
    fun updatePresetText(id: Long, text: String): Boolean {
        val cv = ContentValues().apply { put("text", text.trim()) }
        return writableDatabase.update("prompt_presets", cv, "id=? AND builtin=0", arrayOf(id.toString())) > 0
    }

    /** id=0 表示不选中任何预设；其余置 0，目标置 1 */
    fun setActivePreset(id: Long) {
        val db = writableDatabase
        db.execSQL("UPDATE prompt_presets SET active=0")
        if (id > 0) db.execSQL("UPDATE prompt_presets SET active=1 WHERE id=?", arrayOf(id.toString()))
    }

    // ================= 关联词拓展池（v6） =================

    /** filter: confirmed(0/1, 缺省全部), wordId(主词限定), q(文本模糊) */
    fun listLinks(filter: JSONObject?): JSONArray {
        val where = StringBuilder("1=1")
        val args = ArrayList<String>()
        if (filter != null) {
            if (filter.has("confirmed")) { where.append(" AND confirmed=?"); args.add(filter.optInt("confirmed").toString()) }
            if (filter.has("wordId")) { where.append(" AND word_id=?"); args.add(filter.optLong("wordId").toString()) }
            val q = filter.optString("q")
            if (q.isNotEmpty()) { where.append(" AND linked LIKE ?"); args.add("%$q%") }
        }
        val arr = JSONArray()
        val c = readableDatabase.rawQuery(
            "SELECT * FROM word_links WHERE $where ORDER BY confirmed ASC, created_at DESC",
            args.toTypedArray()
        )
        while (c.moveToNext()) arr.put(linkToJson(c))
        c.close()
        return arr
    }

    fun saveLink(json: JSONObject): Long {
        val cv = ContentValues().apply {
            put("word_id", json.optLong("wordId", 0L))
            put("linked", json.optString("linked").trim())
            put("relation", json.optString("relation", ""))
            put("meaning", json.optString("meaning", ""))
            put("source", json.optString("source", "ai"))
            put("confirmed", if (json.optInt("confirmed") == 1) 1 else 0)
            put("verified", if (json.optInt("verified") == 1) 1 else 0)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("word_links", null, cv)
    }

    fun deleteLink(id: Long) {
        writableDatabase.delete("word_links", "id=?", arrayOf(id.toString()))
    }

    /** 候选收录进主库：confirmed=1，绑定主词 id，标记已复核 */
    fun confirmLink(id: Long, wordId: Long) {
        val cv = ContentValues().apply { put("confirmed", 1); put("word_id", wordId); put("verified", 1) }
        writableDatabase.update("word_links", cv, "id=?", arrayOf(id.toString()))
    }

    fun markLinkVerified(id: Long) {
        writableDatabase.execSQL("UPDATE word_links SET verified=1 WHERE id=?", arrayOf(id.toString()))
    }

    /** 复核回写：更新关联词释义并标记已复核 */
    fun updateLinkMeaning(id: Long, meaning: String, verified: Int) {
        val cv = ContentValues().apply {
            put("meaning", meaning)
            put("verified", verified)
        }
        writableDatabase.update("word_links", cv, "id=?", arrayOf(id.toString()))
    }

    /** 还没有任何关联词记录（含待确认）的词：批量补关联词用，按录入次数倒序优先 */
    fun listWordsWithoutLinks(limit: Int): JSONArray {
        val arr = JSONArray()
        val c = readableDatabase.rawQuery(
            "SELECT w.id, w.word, w.meaning FROM words w " +
                "LEFT JOIN word_links l ON l.word_id = w.id " +
                "WHERE l.id IS NULL GROUP BY w.id " +
                "ORDER BY w.hit_count DESC, w.id DESC LIMIT ?",
            arrayOf(limit.toString())
        )
        while (c.moveToNext()) {
            arr.put(JSONObject().apply {
                put("id", c.getLong(0))
                put("word", c.getString(1) ?: "")
                put("meaning", c.getString(2) ?: "")
            })
        }
        c.close()
        return arr
    }

    /** 待补关联词的词数量（拓展池按钮上显示） */
    fun countWordsWithoutLinks(): Int {
        val c = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM words w LEFT JOIN word_links l ON l.word_id = w.id WHERE l.id IS NULL",
            null
        )
        var n = 0
        if (c.moveToFirst()) n = c.getInt(0)
        c.close()
        return n
    }

    private fun linkToJson(c: android.database.Cursor): JSONObject = JSONObject().apply {
        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
        put("word_id", c.getLong(c.getColumnIndexOrThrow("word_id")))
        put("linked", c.getString(c.getColumnIndexOrThrow("linked")) ?: "")
        put("relation", c.getString(c.getColumnIndexOrThrow("relation")) ?: "")
        put("meaning", c.getString(c.getColumnIndexOrThrow("meaning")) ?: "")
        put("source", c.getString(c.getColumnIndexOrThrow("source")) ?: "ai")
        put("confirmed", c.getInt(c.getColumnIndexOrThrow("confirmed")))
        put("verified", c.getInt(c.getColumnIndexOrThrow("verified")))
        put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")))
    }

    // ================= 导出数据源 =================

    fun allWords(): List<WordRow> {
        val list = ArrayList<WordRow>()
        val c = readableDatabase.rawQuery("SELECT * FROM words ORDER BY created_at DESC", null)
        while (c.moveToNext()) list.add(fromCursor(c))
        c.close()
        return list
    }

    fun allLogs(limit: Int): List<LogRow> {
        val list = ArrayList<LogRow>()
        val sql = if (limit > 0)
            "SELECT r.*, w.word FROM review_records r LEFT JOIN words w ON r.word_id=w.id ORDER BY r.created_at DESC LIMIT $limit"
        else
            "SELECT r.*, w.word FROM review_records r LEFT JOIN words w ON r.word_id=w.id ORDER BY r.created_at DESC"
        val c = readableDatabase.rawQuery(sql, null)
        while (c.moveToNext()) {
            list.add(LogRow(c.getLong(0), c.getLong(1), c.getString(5) ?: "", c.getString(2) ?: "", c.getInt(3), c.getLong(4)))
        }
        c.close()
        return list
    }

    // ================= 辅助 =================

    private fun toJson(c: android.database.Cursor): JSONObject {
        return JSONObject().apply {
            put("id", c.getLong(c.getColumnIndexOrThrow("id")))
            put("word", c.getString(c.getColumnIndexOrThrow("word")))
            put("phonetic", c.getString(c.getColumnIndexOrThrow("phonetic")) ?: "")
            put("pos", c.getString(c.getColumnIndexOrThrow("pos")) ?: "")
            put("meaning", c.getString(c.getColumnIndexOrThrow("meaning")) ?: "")
            put("sentence", c.getString(c.getColumnIndexOrThrow("sentence")) ?: "")
            put("source", c.getString(c.getColumnIndexOrThrow("source")) ?: "")
            put("mastery", c.getString(c.getColumnIndexOrThrow("mastery")) ?: "陌生")
            put("repetitions", c.getInt(c.getColumnIndexOrThrow("repetitions")))
            put("ease", c.getDouble(c.getColumnIndexOrThrow("ease")))
            put("interval_days", c.getDouble(c.getColumnIndexOrThrow("interval_days")))
            put("due_at", c.getLong(c.getColumnIndexOrThrow("due_at")))
            put("lapses", c.getInt(c.getColumnIndexOrThrow("lapses")))
            put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")))
            put("hit_count", c.getInt(c.getColumnIndexOrThrow("hit_count")))
            put("verified", c.getInt(c.getColumnIndexOrThrow("verified")))
        }
    }

    private fun fromCursor(c: android.database.Cursor): WordRow = WordRow(
        c.getLong(c.getColumnIndexOrThrow("id")),
        c.getString(c.getColumnIndexOrThrow("word")) ?: "",
        c.getString(c.getColumnIndexOrThrow("phonetic")) ?: "",
        c.getString(c.getColumnIndexOrThrow("pos")) ?: "",
        c.getString(c.getColumnIndexOrThrow("meaning")) ?: "",
        c.getString(c.getColumnIndexOrThrow("sentence")) ?: "",
        c.getString(c.getColumnIndexOrThrow("source")) ?: "",
        c.getString(c.getColumnIndexOrThrow("mastery")) ?: "陌生",
        c.getInt(c.getColumnIndexOrThrow("repetitions")),
        c.getDouble(c.getColumnIndexOrThrow("ease")),
        c.getDouble(c.getColumnIndexOrThrow("interval_days")),
        c.getLong(c.getColumnIndexOrThrow("due_at")),
        c.getInt(c.getColumnIndexOrThrow("lapses")),
        c.getLong(c.getColumnIndexOrThrow("created_at")),
        c.getInt(c.getColumnIndexOrThrow("hit_count"))
    )
}
