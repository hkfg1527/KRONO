package com.example.myapplication.agent.toolbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.util.Locale
import java.util.UUID

/** Private watch data. The plan and personal ledger have separate bounded stores. */
internal object PocketLists {
    private const val LIMIT = 100
    private const val PAGE_LIMIT = 10
    private const val RECENT_OPEN_LIMIT = 5
    private val WHITESPACE_REGEX = Regex("\\s+")
    val lists = listOf("todo", "shopping", "notes", "expenses")
    val movableLists = lists - "expenses"
    const val BATCH_LIMIT = 10

    private data class DuplicateKey(val list: String, val normalizedText: String, val amount: String)

    private data class IndexedItem(val index: Int, val item: JSONObject)

    private fun normalizeText(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ")

    private fun duplicateKey(item: JSONObject): DuplicateKey {
        val itemList = item.getString("list")
        val amount = if (itemList == "expenses") item.optString("amount", "") else ""
        return DuplicateKey(itemList, normalizeText(item.getString("text")), amount)
    }

    private fun inScope(item: JSONObject, list: String): Boolean =
        list.isEmpty() || list == item.getString("list")

    private fun validatedText(args: JSONObject): String {
        val text = (args.opt("text") as? String).orEmpty().trim()
        require(text.length in 1..240) { "内容须为 1 至 240 字" }
        return text
    }

    private fun validatedAmount(args: JSONObject): String {
        val value = args.optString("amount")
        require(value.matches(Regex("[0-9]{1,8}([.][0-9]{1,2})?")) &&
            value.toBigDecimal().signum() > 0) { "请输入正数金额，最多两位小数" }
        return value.toBigDecimal().setScale(2).toPlainString()
    }

    private fun spending(items: JSONArray, args: JSONObject): JSONObject {
        val offset = args.optInt("offset", 0)
        require(offset >= 0)
        val query = normalizeText(args.optString("query").take(120))
        val groups = (0 until items.length()).asSequence().map { items.getJSONObject(it) }
            .filter { it.getString("list") == "expenses" }
            .groupBy { normalizeText(it.getString("text")) }
            .filterKeys { it.contains(query) }
            .mapValues { (_, rows) -> rows.size to rows.sumOf { it.getString("amount").toBigDecimal() } }
        val page = JSONArray()
        groups.entries.sortedByDescending { it.value.second }.drop(offset).take(PAGE_LIMIT)
            .forEach { (label, stats) ->
                page.put(JSONObject().put("text", label).put("count", stats.first)
                    .put("total", stats.second.toPlainString()))
            }
        val total = groups.values.sumOf { it.second }.setScale(2)
        return JSONObject().put("status", "success").put("action", "spending")
            .put("total", total.toPlainString()).put("groups", page)
            .put("offset", offset).put("group_count", groups.size)
    }

    @Synchronized
    fun execute(context: Context, plan: Boolean, args: JSONObject): JSONObject {
        val key = if (plan) "plan" else "personal"
        val store = context.getSharedPreferences("wrist_lists", Context.MODE_PRIVATE)
        val items = JSONArray(store.getString(key, "[]") ?: "[]")
        val list = if (plan) "plan" else args.optString("list", "")
        require(plan || list.isEmpty() || list in lists) { "未知清单" }
        val action = args.getString("action")
        val result = JSONObject().put("status", "success")
        when (action) {
            "spending" -> {
                require(!plan && (list.isEmpty() || list == "expenses")) { "仅支持支出清单" }
                return spending(items, args)
            }
            "complete_many", "reopen_many" -> {
                val ids = requireNotNull(args.optJSONArray("ids")) { "需要条目 id 数组" }
                require(ids.length() in 1..BATCH_LIMIT) { "每次操作 1 至 10 条" }
                val requested = (0 until ids.length()).map { ids.opt(it) as? String }.toSet()
                require(requested.size == ids.length() && requested.none { it.isNullOrBlank() }) { "id 为空或重复" }
                val matches = (0 until items.length()).map { items.getJSONObject(it) }
                    .filter { inScope(it, list) && it.getString("id") in requested }
                require(matches.size == requested.size && matches.map { it.getString("id") }.toSet() == requested) {
                    "请先核对条目及所属清单"
                }
                val done = action == "complete_many"
                val changes = matches.filter { it.getBoolean("done") != done }
                if (changes.isNotEmpty()) {
                    changes.forEach { it.put("done", done) }
                    check(store.edit().putString(key, items.toString()).commit()) { "无法保存清单" }
                }
                return result.put("action", action).put("done", done).put("changed_count", changes.size)
                    .put("matched_count", matches.size)
            }
            "list" -> {
                val query = args.optString("query").take(120)
                val offset = args.optInt("offset", 0)
                require(offset >= 0)
                val page = JSONArray()
                var count = 0
                var total = BigDecimal("0.00")
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (!inScope(item, list)) continue
                    if (!item.getString("text").contains(query, ignoreCase = true)) continue
                    if (count++ >= offset && page.length() < PAGE_LIMIT) page.put(item)
                    if (item.has("amount")) total += item.getString("amount").toBigDecimal()
                }
                if (list == "expenses") result.put("total", total.toPlainString())
                return result.put("items", page).put("count", count).put("offset", offset)
            }
            "search" -> {
                val query = (args.opt("query") as? String).orEmpty().trim().take(120)
                val includeDone = args.optBoolean("include_done", true)
                val offset = args.optInt("offset", 0)
                require(offset >= 0)
                val page = JSONArray()
                var totalCount = 0
                var matchedCount = 0
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (!inScope(item, list)) continue
                    totalCount++
                    if (!includeDone && item.optBoolean("done", false)) continue
                    if (query.isNotEmpty() && !item.getString("text").contains(query, ignoreCase = true)) continue
                    if (matchedCount++ >= offset && page.length() < PAGE_LIMIT) page.put(item)
                }
                return result
                    .put("action", action)
                    .put("query", query)
                    .put("items", page)
                    .put("total_count", totalCount)
                    .put("matched_count", matchedCount)
            }
            "summary" -> {
                var totalCount = 0
                var openCount = 0
                var doneCount = 0
                val groupCounts = HashMap<DuplicateKey, Int>()
                val openItems = ArrayList<IndexedItem>()
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (!inScope(item, list)) continue
                    totalCount++
                    if (item.optBoolean("done", false)) {
                        doneCount++
                    } else {
                        openCount++
                        openItems.add(IndexedItem(i, item))
                    }
                    val dupKey = duplicateKey(item)
                    groupCounts[dupKey] = (groupCounts[dupKey] ?: 0) + 1
                }
                val duplicateGroupCount = groupCounts.values.count { it >= 2 }
                val recentOpen = JSONArray()
                openItems.sortedWith(
                    compareByDescending<IndexedItem> { it.item.optLong("created_ms", Long.MIN_VALUE) }
                        .thenByDescending { it.index }
                ).take(RECENT_OPEN_LIMIT).forEach { recentOpen.put(it.item.getString("text")) }
                return result
                    .put("action", action)
                    .put("total_count", totalCount)
                    .put("open_count", openCount)
                    .put("done_count", doneCount)
                    .put("duplicate_group_count", duplicateGroupCount)
                    .put("recent_open", recentOpen)
            }
            "merge_duplicates" -> {
                val groups = LinkedHashMap<DuplicateKey, MutableList<IndexedItem>>()
                var scopedCount = 0
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (!inScope(item, list)) continue
                    scopedCount++
                    groups.getOrPut(duplicateKey(item)) { ArrayList() }.add(IndexedItem(i, item))
                }
                val droppedIndices = HashSet<Int>()
                val keptOverrides = HashMap<Int, JSONObject>()
                for (group in groups.values) {
                    if (group.size < 2) continue
                    val earliest = group.sortedWith(
                        compareBy<IndexedItem> { it.item.optLong("created_ms", Long.MAX_VALUE) }
                            .thenBy { it.index }
                    ).first()
                    val mergedDone = group.any { it.item.optBoolean("done", false) }
                    keptOverrides[earliest.index] = JSONObject(earliest.item.toString()).put("done", mergedDone)
                    for (member in group) {
                        if (member.index != earliest.index) droppedIndices.add(member.index)
                    }
                }
                val mergedCount = droppedIndices.size
                if (mergedCount > 0) {
                    val mergedItems = JSONArray()
                    for (i in 0 until items.length()) {
                        if (i in droppedIndices) continue
                        mergedItems.put(keptOverrides[i] ?: items.getJSONObject(i))
                    }
                    check(store.edit().putString(key, mergedItems.toString()).commit()) { "无法保存清单" }
                }
                return result
                    .put("action", action)
                    .put("merged_count", mergedCount)
                    .put("remaining_count", scopedCount - mergedCount)
            }
        }
        val item = if (action == "add") {
            require(items.length() < LIMIT) { "已满 100 条，请先整理旧记录" }
            val text = validatedText(args)
            val entry = JSONObject().put("id", UUID.randomUUID().toString())
                .put("list", list.ifEmpty { "todo" }).put("text", text)
                .put("created_ms", System.currentTimeMillis()).put("done", false)
            if (list == "expenses") entry.put("amount", validatedAmount(args))
            items.put(entry)
            entry
        } else {
            val id = args.getString("id")
            val index = (0 until items.length()).firstOrNull { items.getJSONObject(it).getString("id") == id }
                ?: error("找不到指定条目")
            val entry = items.getJSONObject(index)
            require(list.isEmpty() || entry.getString("list") == list) { "条目不属于指定清单" }
            when (action) {
                "edit" -> {
                    require(args.has("text") || args.has("amount")) { "需要新内容或支出金额" }
                    if (args.has("amount")) {
                        require(!plan && entry.getString("list") == "expenses") { "只有支出可修改金额" }
                        entry.put("amount", validatedAmount(args))
                    }
                    if (args.has("text")) entry.put("text", validatedText(args))
                }
                "move" -> {
                    val target = args.optString("target_list")
                    require(!plan && entry.getString("list") in movableLists && target in movableLists) {
                        "仅可在待办、购物和笔记间移动"
                    }
                    entry.put("list", target)
                    result.put("list", target)
                }
                "complete", "reopen" -> entry.put("done", action == "complete")
                "remove" -> items.remove(index)
                else -> error("未知清单操作")
            }
            entry
        }
        check(store.edit().putString(key, items.toString()).commit()) { "无法保存清单" }
        return result.put("id", item.getString("id")).put("done", item.getBoolean("done")).put("action", action)
    }
}
