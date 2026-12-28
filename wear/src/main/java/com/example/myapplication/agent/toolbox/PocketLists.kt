package com.example.myapplication.agent.toolbox

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import com.example.myapplication.agent.runtime.ipc.RuntimeSettingsProvider
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.UUID

/** Private watch data. The plan and personal ledger have separate bounded stores. */
internal object PocketLists {
    private const val LIMIT = 100
    private const val PAGE_LIMIT = 10
    private const val RECENT_OPEN_LIMIT = 5
    const val BATCH_LIMIT = 10
    const val MAX_TAGS = 6
    const val MAX_TAG_LENGTH = 24
    const val MAX_TEMPLATES = 20
    const val MAX_TEMPLATE_NAME_LENGTH = 60
    const val MAX_UNDO_STEPS = 10
    const val MAX_ARCHIVED = 100
    const val MAX_EXPORT_BYTES = 16 * 1024
    const val DEFAULT_PRIORITY = "normal"

    private const val CSV_HEADER = "id,list,text,done,priority,tags,due_date,amount,created_ms"
    private const val MARKDOWN_HEADER =
        "| List | Text | Done | Priority | Tags | Due Date | Amount |\n" +
            "| --- | --- | --- | --- | --- | --- | --- |"
    private fun markdownTruncationNote(exported: Int, total: Int): String =
        "\n(truncated: showing $exported of $total items)"

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val CONTROL_REGEX = Regex("[\\p{Cntrl}]")
    private val AMOUNT_REGEX = Regex("[0-9]{1,8}([.][0-9]{1,2})?")
    private val ISO_DATE_REGEX = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
    private val STRICT_DATE_FORMATTER = DateTimeFormatter.ofPattern("uuuu-MM-dd")
        .withResolverStyle(ResolverStyle.STRICT)
    private val FORMULA_PREFIXES = setOf('=', '+', '-', '@', '\t', '\r')

    val lists = listOf("todo", "shopping", "notes", "expenses")
    val movableLists = lists - "expenses"
    val priorities = listOf("low", "normal", "high")
    val dueFilters = listOf("overdue", "today", "upcoming", "any")
    val exportFormats = listOf("csv", "markdown")

    private data class DuplicateKey(val list: String, val normalizedText: String, val amount: String)

    private data class IndexedItem(val index: Int, val item: JSONObject)

    private data class ItemFilter(
        val query: String,
        val includeDone: Boolean,
        val done: Boolean?,
        val tag: String?,
        val priority: String?,
        val dueFilter: String,
    )

    private fun normalizeText(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ")

    private fun cloneJson(obj: JSONObject): JSONObject = JSONObject(obj.toString())

    private fun duplicateKey(item: JSONObject): DuplicateKey {
        val itemList = item.getString("list")
        val amount = if (itemList == "expenses") item.optString("amount", "") else ""
        return DuplicateKey(itemList, normalizeText(item.getString("text")), amount)
    }

    private fun inScope(item: JSONObject, list: String): Boolean =
        list.isEmpty() || list == item.getString("list")

    private fun optionalStringArg(args: JSONObject, key: String): String? {
        if (!args.has(key) || args.isNull(key)) return null
        return args.opt(key) as? String ?: throw IllegalArgumentException("$key 须为字符串")
    }

    private fun optionalBooleanArg(args: JSONObject, key: String, default: Boolean?): Boolean? {
        if (!args.has(key) || args.isNull(key)) return default
        return args.opt(key) as? Boolean ?: throw IllegalArgumentException("$key 须为布尔值")
    }

    private fun validatedText(args: JSONObject): String {
        val text = (args.opt("text") as? String).orEmpty().trim()
        require(text.length in 1..240) { "内容须为 1 至 240 字" }
        return text
    }

    private fun validatedAmount(args: JSONObject): String {
        val value = (args.opt("amount") as? String).orEmpty()
        require(AMOUNT_REGEX.matches(value) && value.toBigDecimal().signum() > 0) {
            "请输入正数金额，最多两位小数"
        }
        return value.toBigDecimal().setScale(2).toPlainString()
    }

    private fun validatedPriorityValue(raw: String): String {
        val normalized = raw.trim().lowercase(Locale.ROOT)
        require(normalized in priorities) { "priority 仅支持 low/normal/high" }
        return normalized
    }

    private fun parsePriorityArg(args: JSONObject, allowDefault: Boolean): String {
        val raw = optionalStringArg(args, "priority")
        if (raw == null) {
            require(allowDefault) { "priority 仅支持 low/normal/high" }
            return DEFAULT_PRIORITY
        }
        return validatedPriorityValue(raw)
    }

    private fun sanitizeSingleTag(raw: String): String {
        val cleaned = raw
            .replace(CONTROL_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .trimStart('#')
            .trim()
            .lowercase(Locale.ROOT)
        return cleaned.take(MAX_TAG_LENGTH).trim()
    }

    private fun parseTagsArg(args: JSONObject): List<String> {
        if (!args.has("tags") || args.isNull("tags")) return emptyList()
        val array = args.opt("tags") as? JSONArray
            ?: throw IllegalArgumentException("tags 须为字符串数组")
        val deduped = LinkedHashSet<String>()
        for (i in 0 until array.length()) {
            val raw = array.opt(i) as? String
                ?: throw IllegalArgumentException("tags 元素须为字符串")
            val sanitized = sanitizeSingleTag(raw)
            if (sanitized.isNotEmpty()) deduped.add(sanitized)
        }
        require(deduped.size <= MAX_TAGS) { "标签最多 $MAX_TAGS 个" }
        return deduped.toList()
    }

    private fun parseIsoDate(raw: String): LocalDate {
        val trimmed = raw.trim()
        require(ISO_DATE_REGEX.matches(trimmed)) { "dueDate 须为 YYYY-MM-DD 日期" }
        return try {
            LocalDate.parse(trimmed, STRICT_DATE_FORMATTER)
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("dueDate 不是有效日期: $trimmed")
        }
    }

    private fun parseDueDateArg(args: JSONObject): String? {
        val raw = optionalStringArg(args, "dueDate") ?: return null
        if (raw.trim().isEmpty()) return null
        return parseIsoDate(raw).format(STRICT_DATE_FORMATTER)
    }

    private fun validatedTemplateName(args: JSONObject): String {
        val raw = optionalStringArg(args, "name") ?: throw IllegalArgumentException("需要模板名称 name")
        val name = raw.trim()
        require(name.length in 1..MAX_TEMPLATE_NAME_LENGTH && name.none { it.isISOControl() }) {
            "模板名称须为 1 至 $MAX_TEMPLATE_NAME_LENGTH 字"
        }
        return name
    }

    private fun itemTags(item: JSONObject): List<String> {
        val array = item.optJSONArray("tags") ?: return emptyList()
        val result = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val raw = array.opt(i) as? String ?: continue
            val sanitized = sanitizeSingleTag(raw)
            if (sanitized.isNotEmpty() && sanitized !in result) result.add(sanitized)
        }
        return result
    }

    private fun itemPriority(item: JSONObject): String {
        val raw = item.opt("priority") as? String ?: return DEFAULT_PRIORITY
        val normalized = raw.trim().lowercase(Locale.ROOT)
        return if (normalized in priorities) normalized else DEFAULT_PRIORITY
    }

    private fun itemDueDate(item: JSONObject): String? {
        val raw = item.opt("dueDate") as? String ?: return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !ISO_DATE_REGEX.matches(trimmed)) return null
        return try {
            LocalDate.parse(trimmed, STRICT_DATE_FORMATTER).format(STRICT_DATE_FORMATTER)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun itemView(item: JSONObject): JSONObject {
        val copy = cloneJson(item)
        copy.put("done", item.optBoolean("done", false))
        copy.put("priority", itemPriority(item))
        copy.put("tags", JSONArray(itemTags(item)))
        val due = itemDueDate(item)
        if (due != null) copy.put("dueDate", due) else copy.remove("dueDate")
        return copy
    }

    private fun jsonItemsEqual(a: JSONObject, b: JSONObject): Boolean {
        val amountA = if (a.has("amount") && !a.isNull("amount")) a.optString("amount", "") else ""
        val amountB = if (b.has("amount") && !b.isNull("amount")) b.optString("amount", "") else ""
        return a.optString("id", "") == b.optString("id", "") &&
            a.optString("list", "") == b.optString("list", "") &&
            a.optString("text", "") == b.optString("text", "") &&
            a.optBoolean("done", false) == b.optBoolean("done", false) &&
            a.optLong("created_ms", 0L) == b.optLong("created_ms", 0L) &&
            amountA == amountB &&
            itemPriority(a) == itemPriority(b) &&
            itemTags(a) == itemTags(b) &&
            itemDueDate(a) == itemDueDate(b)
    }

    private fun parseFilter(args: JSONObject, trimQuery: Boolean): ItemFilter {
        val rawQuery = (args.opt("query") as? String).orEmpty()
        val query = (if (trimQuery) rawQuery.trim() else rawQuery).take(120)
        val includeDone = optionalBooleanArg(args, "include_done", true) ?: true
        val done = optionalBooleanArg(args, "done", null)
        val rawTag = optionalStringArg(args, "tag")
        val tag = rawTag?.let { sanitizeSingleTag(it).ifEmpty { null } }
        val rawPriority = optionalStringArg(args, "priority")
        val priority = rawPriority?.trim()?.takeIf { it.isNotEmpty() }?.let { validatedPriorityValue(it) }
        val rawDueFilter = optionalStringArg(args, "dueFilter")
        val dueFilter = if (rawDueFilter == null || rawDueFilter.trim().isEmpty()) {
            "any"
        } else {
            val normalized = rawDueFilter.trim().lowercase(Locale.ROOT)
            require(normalized in dueFilters) { "dueFilter 仅支持 overdue/today/upcoming/any" }
            normalized
        }
        return ItemFilter(
            query = query,
            includeDone = includeDone,
            done = done,
            tag = tag,
            priority = priority,
            dueFilter = dueFilter,
        )
    }

    private fun matchesDueFilter(
        item: JSONObject,
        itemDone: Boolean,
        dueFilter: String,
        today: LocalDate,
    ): Boolean {
        if (dueFilter == "any") return true
        val dueString = itemDueDate(item) ?: return false
        val due = LocalDate.parse(dueString, STRICT_DATE_FORMATTER)
        return when (dueFilter) {
            "overdue" -> !itemDone && due.isBefore(today)
            "today" -> due.isEqual(today)
            "upcoming" -> !itemDone && due.isAfter(today)
            else -> true
        }
    }

    private fun matchesFilter(
        item: JSONObject,
        list: String,
        filter: ItemFilter,
        today: LocalDate,
    ): Boolean {
        if (!inScope(item, list)) return false
        val itemDone = item.optBoolean("done", false)
        if (!filter.includeDone && itemDone) return false
        if (filter.done != null && itemDone != filter.done) return false
        if (filter.query.isNotEmpty() && !item.getString("text").contains(filter.query, ignoreCase = true)) {
            return false
        }
        if (filter.tag != null && filter.tag !in itemTags(item)) return false
        if (filter.priority != null && itemPriority(item) != filter.priority) return false
        return matchesDueFilter(item, itemDone, filter.dueFilter, today)
    }

    private fun loadArray(store: android.content.SharedPreferences, key: String): JSONArray =
        JSONArray(store.getString(key, "[]") ?: "[]")

    private fun undoKey(key: String): String = "${key}_undo"

    private fun archiveKey(key: String): String = "${key}_archived"

    private fun templateKey(key: String): String = "${key}_templates"

    private fun itemAmount(item: JSONObject): BigDecimal {
        if (item.optString("list") != "expenses" || !item.has("amount") || item.isNull("amount")) {
            return BigDecimal.ZERO
        }
        return item.getString("amount").toBigDecimal()
    }

    private fun sumExpenses(items: Sequence<JSONObject>): BigDecimal =
        items.fold(BigDecimal.ZERO) { acc, item -> acc + itemAmount(item) }.setScale(2)

    private fun makeChange(
        id: String,
        before: JSONObject?,
        beforeIndex: Int,
        after: JSONObject?,
        archivedBefore: Boolean = false,
        archivedAfter: Boolean = false,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("before", before ?: JSONObject.NULL)
        .put("before_index", beforeIndex)
        .put("after", after ?: JSONObject.NULL)
        .put("archived_before", archivedBefore)
        .put("archived_after", archivedAfter)

    private fun pushUndo(
        undo: JSONArray,
        action: String,
        changes: JSONArray,
        evictedArchived: JSONArray? = null,
    ) {
        val entry = JSONObject()
            .put("action", action)
            .put("ts_ms", System.currentTimeMillis())
            .put("changes", changes)
        if (evictedArchived != null && evictedArchived.length() > 0) {
            entry.put("evicted_archived", evictedArchived)
        }
        undo.put(entry)
        while (undo.length() > MAX_UNDO_STEPS) {
            undo.remove(0)
        }
    }

    private fun performUndo(
        store: android.content.SharedPreferences,
        key: String,
        items: JSONArray,
    ): JSONObject {
        val undo = loadArray(store, undoKey(key))
        val result = JSONObject().put("status", "success").put("action", "undo")
        if (undo.length() == 0) {
            return result
                .put("undone", false)
                .put("restored_count", 0)
                .put("removed_count", 0)
                .put("remaining_undo_count", 0)
        }
        val lastIndex = undo.length() - 1
        val entry = undo.getJSONObject(lastIndex)
        val changes = entry.optJSONArray("changes") ?: JSONArray()
        val evictedArchived = entry.optJSONArray("evicted_archived") ?: JSONArray()

        val activeList = ArrayList<JSONObject>(items.length())
        for (i in 0 until items.length()) activeList.add(items.getJSONObject(i))
        val activeIndexById = HashMap<String, Int>(activeList.size)
        for (i in activeList.indices) activeIndexById[activeList[i].getString("id")] = i

        val toRemoveIds = HashSet<String>()
        val toReplace = HashMap<String, JSONObject>()
        val toInsert = ArrayList<IndexedItem>()
        val unarchiveIds = HashSet<String>()
        val affectedIds = JSONArray()

        for (i in 0 until changes.length()) {
            val change = changes.getJSONObject(i)
            val id = change.getString("id")
            affectedIds.put(id)
            val before = change.optJSONObject("before")
            val beforeIndex = change.optInt("before_index", activeList.size)
            val archivedBefore = change.optBoolean("archived_before", false)
            val archivedAfter = change.optBoolean("archived_after", false)
            if (archivedAfter && !archivedBefore) unarchiveIds.add(id)
            if (before == null) {
                toRemoveIds.add(id)
            } else if (id in activeIndexById) {
                toReplace[id] = cloneJson(before)
            } else {
                toInsert.add(IndexedItem(beforeIndex, cloneJson(before)))
            }
        }

        val currentRemaining = activeList.count { it.getString("id") !in toRemoveIds }
        check(currentRemaining + toInsert.size <= LIMIT) { "恢复后超出 $LIMIT 条上限，请先整理旧记录" }

        val updatedActive = ArrayList<JSONObject>(currentRemaining + toInsert.size)
        var restoredCount = 0
        var removedCount = 0
        for (existing in activeList) {
            val id = existing.getString("id")
            if (id in toRemoveIds) {
                removedCount++
                continue
            }
            val replacement = toReplace[id]
            if (replacement != null) {
                updatedActive.add(replacement)
                restoredCount++
            } else {
                updatedActive.add(existing)
            }
        }
        for (pending in toInsert.sortedBy { it.index }) {
            val pos = pending.index.coerceIn(0, updatedActive.size)
            updatedActive.add(pos, pending.item)
            restoredCount++
        }

        val newItems = JSONArray()
        updatedActive.forEach { newItems.put(it) }
        undo.remove(lastIndex)

        val editor = store.edit()
            .putString(key, newItems.toString())
            .putString(undoKey(key), undo.toString())

        if (unarchiveIds.isNotEmpty() || evictedArchived.length() > 0) {
            val archived = loadArray(store, archiveKey(key))
            val rebuiltArchived = JSONArray()
            for (i in 0 until evictedArchived.length()) {
                rebuiltArchived.put(cloneJson(evictedArchived.getJSONObject(i)))
            }
            for (i in 0 until archived.length()) {
                val archivedItem = archived.getJSONObject(i)
                if (archivedItem.getString("id") in unarchiveIds) continue
                rebuiltArchived.put(archivedItem)
            }
            while (rebuiltArchived.length() > MAX_ARCHIVED) {
                rebuiltArchived.remove(0)
            }
            editor.putString(archiveKey(key), rebuiltArchived.toString())
        }

        check(editor.commit()) { "无法保存清单" }
        return result
            .put("undone", true)
            .put("undone_action", entry.optString("action", ""))
            .put("restored_count", restoredCount)
            .put("removed_count", removedCount)
            .put("affected_ids", affectedIds)
            .put("remaining_undo_count", undo.length())
    }

    private fun spending(
        items: JSONArray,
        archived: JSONArray,
        args: JSONObject,
    ): JSONObject {
        val offset = args.optInt("offset", 0)
        require(offset >= 0)
        val includeArchived = optionalBooleanArg(args, "include_archived", false) ?: false
        val query = normalizeText((args.opt("query") as? String).orEmpty().take(120))
        val activeRows = (0 until items.length()).asSequence()
            .map { items.getJSONObject(it) }
            .filter { it.getString("list") == "expenses" }
            .filter { normalizeText(it.getString("text")).contains(query) }
            .toList()
        val archivedRows = (0 until archived.length()).asSequence()
            .map { archived.getJSONObject(it) }
            .filter { it.getString("list") == "expenses" }
            .filter { normalizeText(it.getString("text")).contains(query) }
            .toList()
        val activeTotal = sumExpenses(activeRows.asSequence())
        val archivedTotal = sumExpenses(archivedRows.asSequence())
        val selectedRows = if (includeArchived) activeRows + archivedRows else activeRows
        val groups = selectedRows
            .groupBy { normalizeText(it.getString("text")) }
            .mapValues { (_, rows) -> rows.size to rows.sumOf { it.getString("amount").toBigDecimal() } }
        val page = JSONArray()
        groups.entries.sortedByDescending { it.value.second }.drop(offset).take(PAGE_LIMIT)
            .forEach { (label, stats) ->
                page.put(
                    JSONObject()
                        .put("text", label)
                        .put("count", stats.first)
                        .put("total", stats.second.toPlainString())
                )
            }
        val total = groups.values.sumOf { it.second }.setScale(2)
        return JSONObject()
            .put("status", "success")
            .put("action", "spending")
            .put("total", total.toPlainString())
            .put("active_total", activeTotal.toPlainString())
            .put("archived_total", archivedTotal.toPlainString())
            .put("include_archived", includeArchived)
            .put("groups", page)
            .put("offset", offset)
            .put("group_count", groups.size)
    }

    private fun archiveCompleted(
        store: android.content.SharedPreferences,
        key: String,
        plan: Boolean,
        items: JSONArray,
        list: String,
    ): JSONObject {
        val archived = loadArray(store, archiveKey(key))
        val remaining = JSONArray()
        val changes = JSONArray()
        val now = System.currentTimeMillis()
        var archivedCount = 0
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (inScope(item, list) && item.optBoolean("done", false)) {
                val snapshot = cloneJson(item)
                val archivedCopy = cloneJson(item).put("archived_ms", now)
                archived.put(archivedCopy)
                changes.put(
                    makeChange(
                        id = item.getString("id"),
                        before = snapshot,
                        beforeIndex = i,
                        after = null,
                        archivedBefore = false,
                        archivedAfter = true,
                    )
                )
                archivedCount++
            } else {
                remaining.put(item)
            }
        }
        val evicted = JSONArray()
        if (archivedCount > 0) {
            while (archived.length() > MAX_ARCHIVED) {
                evicted.put(archived.getJSONObject(0))
                archived.remove(0)
            }
            val undo = loadArray(store, undoKey(key))
            pushUndo(undo, "archive_completed", changes, evictedArchived = evicted)
            check(
                store.edit()
                    .putString(key, remaining.toString())
                    .putString(archiveKey(key), archived.toString())
                    .putString(undoKey(key), undo.toString())
                    .commit()
            ) { "无法保存清单" }
        }
        var remainingScoped = 0
        for (i in 0 until remaining.length()) {
            if (inScope(remaining.getJSONObject(i), list)) remainingScoped++
        }
        val result = JSONObject()
            .put("status", "success")
            .put("action", "archive_completed")
            .put("archived_count", archivedCount)
            .put("evicted_count", evicted.length())
            .put("remaining_count", remainingScoped)
            .put("archive_total_count", archived.length())
        if (!plan) {
            val totalArchivedExpenses = sumExpenses(
                (0 until archived.length()).asSequence().map { archived.getJSONObject(it) }
            )
            result.put("archived_expense_total", totalArchivedExpenses.toPlainString())
        }
        return result
    }

    private fun listArchived(
        store: android.content.SharedPreferences,
        key: String,
        plan: Boolean,
        list: String,
        args: JSONObject,
        today: LocalDate,
    ): JSONObject {
        val archived = loadArray(store, archiveKey(key))
        val filter = parseFilter(args, trimQuery = true)
        val offset = args.optInt("offset", 0)
        require(offset >= 0)
        var scopedTotal = 0
        val matched = ArrayList<JSONObject>()
        var matchedExpenses = BigDecimal.ZERO
        for (i in archived.length() - 1 downTo 0) {
            val item = archived.getJSONObject(i)
            if (!inScope(item, list)) continue
            scopedTotal++
            if (!matchesFilter(item, list, filter, today)) continue
            matched.add(item)
            matchedExpenses += itemAmount(item)
        }
        val page = JSONArray()
        matched.drop(offset).take(PAGE_LIMIT).forEach { page.put(itemView(it)) }
        val result = JSONObject()
            .put("status", "success")
            .put("action", "list_archived")
            .put("items", page)
            .put("count", matched.size)
            .put("total_count", scopedTotal)
            .put("offset", offset)
        if (!plan) {
            val allArchivedExpenses = sumExpenses(
                (0 until archived.length()).asSequence().map { archived.getJSONObject(it) }
            )
            result.put("archived_expense_total", allArchivedExpenses.toPlainString())
            if (list == "expenses") {
                result.put("total", matchedExpenses.setScale(2).toPlainString())
            }
        }
        return result
    }

    private fun findTemplateIndex(templates: JSONArray, args: JSONObject): Int {
        val id = optionalStringArg(args, "id")?.trim().orEmpty()
        if (id.isNotEmpty()) {
            return (0 until templates.length()).firstOrNull {
                templates.getJSONObject(it).optString("id") == id
            } ?: error("找不到指定模板")
        }
        val rawName = optionalStringArg(args, "name")?.trim().orEmpty()
        require(rawName.isNotEmpty()) { "需要模板名称 name 或 id" }
        val normalized = normalizeText(rawName)
        return (0 until templates.length()).firstOrNull {
            templates.getJSONObject(it).optString("normalized_name") == normalized
        } ?: error("找不到指定模板")
    }

    private fun templateSave(
        store: android.content.SharedPreferences,
        key: String,
        plan: Boolean,
        items: JSONArray,
        list: String,
        args: JSONObject,
    ): JSONObject {
        val name = validatedTemplateName(args)
        val normalizedName = normalizeText(name)
        val selected = if (args.has("ids") && !args.isNull("ids")) {
            val ids = args.opt("ids") as? JSONArray ?: throw IllegalArgumentException("ids 须为字符串数组")
            require(ids.length() in 1..LIMIT) { "每次模板操作 1 至 $LIMIT 条" }
            val requested = (0 until ids.length()).map { ids.opt(it) as? String }.toSet()
            require(requested.size == ids.length() && requested.none { it.isNullOrBlank() }) { "id 为空或重复" }
            val matches = (0 until items.length()).map { items.getJSONObject(it) }
                .filter { inScope(it, list) && it.getString("id") in requested }
            require(matches.size == requested.size && matches.map { it.getString("id") }.toSet() == requested) {
                "请先核对条目及所属清单"
            }
            matches
        } else {
            (0 until items.length()).map { items.getJSONObject(it) }.filter { inScope(it, list) }
        }
        require(selected.isNotEmpty()) { "没有可保存为模板的条目" }

        val templates = loadArray(store, templateKey(key))
        val existingIndex = (0 until templates.length()).firstOrNull {
            templates.getJSONObject(it).optString("normalized_name") == normalizedName
        }
        if (existingIndex == null) {
            require(templates.length() < MAX_TEMPLATES) { "模板已满 $MAX_TEMPLATES 个，请先删除旧模板" }
        }

        val blueprintItems = JSONArray()
        for (source in selected) {
            val sourceList = source.getString("list")
            val entry = JSONObject()
                .put("list", sourceList)
                .put("text", source.getString("text"))
                .put("priority", itemPriority(source))
            val tags = itemTags(source)
            if (tags.isNotEmpty()) entry.put("tags", JSONArray(tags))
            val due = itemDueDate(source)
            if (due != null) entry.put("dueDate", due)
            if (sourceList == "expenses" && source.has("amount") && !source.isNull("amount")) {
                entry.put("amount", source.getString("amount"))
            }
            blueprintItems.put(entry)
        }

        val templateId = existingIndex?.let { templates.getJSONObject(it).optString("id").ifBlank { null } }
            ?: UUID.randomUUID().toString()
        val template = JSONObject()
            .put("id", templateId)
            .put("name", name)
            .put("normalized_name", normalizedName)
            .put("list", if (plan) "plan" else list)
            .put("created_ms", System.currentTimeMillis())
            .put("items", blueprintItems)
        if (existingIndex != null) {
            templates.put(existingIndex, template)
        } else {
            templates.put(template)
        }
        check(store.edit().putString(templateKey(key), templates.toString()).commit()) { "无法保存模板" }
        return JSONObject()
            .put("status", "success")
            .put("action", "template_save")
            .put("id", templateId)
            .put("name", name)
            .put("item_count", blueprintItems.length())
            .put("template_count", templates.length())
            .put("replaced", existingIndex != null)
    }

    private fun templateList(
        store: android.content.SharedPreferences,
        key: String,
    ): JSONObject {
        val templates = loadArray(store, templateKey(key))
        val out = JSONArray()
        for (i in 0 until templates.length()) {
            val tpl = templates.getJSONObject(i)
            val tplItems = tpl.optJSONArray("items") ?: JSONArray()
            out.put(
                JSONObject()
                    .put("id", tpl.optString("id"))
                    .put("name", tpl.optString("name"))
                    .put("list", tpl.optString("list"))
                    .put("created_ms", tpl.optLong("created_ms", 0L))
                    .put("item_count", tplItems.length())
                    .put("items", JSONArray(tplItems.toString()))
            )
        }
        return JSONObject()
            .put("status", "success")
            .put("action", "template_list")
            .put("count", out.length())
            .put("templates", out)
    }

    private fun templateRemove(
        store: android.content.SharedPreferences,
        key: String,
        args: JSONObject,
    ): JSONObject {
        val templates = loadArray(store, templateKey(key))
        val index = findTemplateIndex(templates, args)
        val removed = templates.getJSONObject(index)
        templates.remove(index)
        check(store.edit().putString(templateKey(key), templates.toString()).commit()) { "无法保存模板" }
        return JSONObject()
            .put("status", "success")
            .put("action", "template_remove")
            .put("id", removed.optString("id"))
            .put("name", removed.optString("name"))
            .put("template_count", templates.length())
    }

    private fun templateApply(
        store: android.content.SharedPreferences,
        key: String,
        plan: Boolean,
        items: JSONArray,
        list: String,
        args: JSONObject,
    ): JSONObject {
        val templates = loadArray(store, templateKey(key))
        val index = findTemplateIndex(templates, args)
        val template = templates.getJSONObject(index)
        val blueprints = template.optJSONArray("items") ?: JSONArray()
        val rawTarget = optionalStringArg(args, "target_list")?.trim().orEmpty()
        if (plan) {
            require(rawTarget.isEmpty() || rawTarget == "plan") { "计划清单不支持目标清单" }
        } else if (rawTarget.isNotEmpty()) {
            require(rawTarget in lists) { "未知目标清单" }
        }
        val explicitTarget = if (plan) "plan" else rawTarget.ifEmpty { list }
        require(items.length() + blueprints.length() <= LIMIT) {
            "超出 $LIMIT 条上限，请先整理或归档旧记录"
        }

        val existingIds = HashSet<String>(items.length())
        for (i in 0 until items.length()) existingIds.add(items.getJSONObject(i).getString("id"))

        val createdItems = ArrayList<JSONObject>(blueprints.length())
        val now = System.currentTimeMillis()
        for (i in 0 until blueprints.length()) {
            val bp = blueprints.getJSONObject(i)
            val resolvedList = when {
                plan -> "plan"
                explicitTarget.isNotEmpty() -> explicitTarget
                else -> bp.optString("list", "todo").takeIf { it in lists } ?: "todo"
            }
            var freshId = UUID.randomUUID().toString()
            while (freshId in existingIds) {
                freshId = UUID.randomUUID().toString()
            }
            existingIds.add(freshId)
            val entry = JSONObject()
                .put("id", freshId)
                .put("list", resolvedList)
                .put("text", bp.getString("text"))
                .put("created_ms", now)
                .put("done", false)
                .put("priority", itemPriority(bp))
            val tags = itemTags(bp)
            if (tags.isNotEmpty()) entry.put("tags", JSONArray(tags))
            val due = itemDueDate(bp)
            if (due != null) entry.put("dueDate", due)
            if (resolvedList == "expenses") {
                val amount = bp.opt("amount") as? String
                require(!amount.isNullOrBlank() && AMOUNT_REGEX.matches(amount) && amount.toBigDecimal().signum() > 0) {
                    "模板条目缺少支出金额，无法应用到支出清单"
                }
                entry.put("amount", amount.toBigDecimal().setScale(2).toPlainString())
            }
            createdItems.add(entry)
        }

        val changes = JSONArray()
        val createdIds = JSONArray()
        val createdViews = JSONArray()
        for (entry in createdItems) {
            val pos = items.length()
            items.put(entry)
            changes.put(makeChange(entry.getString("id"), before = null, beforeIndex = pos, after = cloneJson(entry)))
            createdIds.put(entry.getString("id"))
            createdViews.put(itemView(entry))
        }
        val undo = loadArray(store, undoKey(key))
        pushUndo(undo, "template_apply", changes)
        check(
            store.edit()
                .putString(key, items.toString())
                .putString(undoKey(key), undo.toString())
                .commit()
        ) { "无法保存清单" }
        return JSONObject()
            .put("status", "success")
            .put("action", "template_apply")
            .put("id", template.optString("id"))
            .put("name", template.optString("name"))
            .put("created_count", createdItems.size)
            .put("created_ids", createdIds)
            .put("items", createdViews)
    }

    private fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    private fun csvCell(raw: String): String {
        val trimmedStart = raw.trimStart()
        val needsPrefix = (raw.isNotEmpty() && raw[0] in FORMULA_PREFIXES) ||
            (trimmedStart.isNotEmpty() && trimmedStart[0] in FORMULA_PREFIXES)
        val safe = if (needsPrefix) "'$raw" else raw
        val needsQuote = safe.any { it == ',' || it == '"' || it == '\r' || it == '\n' }
        return if (needsQuote) {
            "\"${safe.replace("\"", "\"\"")}\""
        } else {
            safe
        }
    }

    private fun csvRow(item: JSONObject): String {
        val amount = if (item.optString("list") == "expenses" && item.has("amount") && !item.isNull("amount")) {
            item.getString("amount")
        } else {
            ""
        }
        val fields = listOf(
            item.optString("id", ""),
            item.optString("list", ""),
            item.optString("text", ""),
            item.optBoolean("done", false).toString(),
            itemPriority(item),
            itemTags(item).joinToString(";"),
            itemDueDate(item).orEmpty(),
            amount,
            item.optLong("created_ms", 0L).toString(),
        )
        return fields.joinToString(",") { csvCell(it) }
    }

    private fun markdownCell(raw: String): String = raw
        .replace("\\", "\\\\")
        .replace("|", "\\|")
        .replace("\r\n", " ")
        .replace("\r", " ")
        .replace("\n", " ")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun markdownRow(item: JSONObject): String {
        val amount = if (item.optString("list") == "expenses" && item.has("amount") && !item.isNull("amount")) {
            item.getString("amount")
        } else {
            ""
        }
        val cells = listOf(
            item.optString("list", ""),
            item.optString("text", ""),
            if (item.optBoolean("done", false)) "yes" else "no",
            itemPriority(item),
            itemTags(item).joinToString(", "),
            itemDueDate(item).orEmpty(),
            amount,
        )
        return "| ${cells.joinToString(" | ") { markdownCell(it) }} |"
    }

    private fun exportItems(
        store: android.content.SharedPreferences,
        key: String,
        items: JSONArray,
        list: String,
        args: JSONObject,
        today: LocalDate,
    ): JSONObject {
        val rawFormat = optionalStringArg(args, "format")
            ?: throw IllegalArgumentException("format 仅支持 csv 或 markdown")
        val format = rawFormat.trim().lowercase(Locale.ROOT)
        require(format in exportFormats) { "format 仅支持 csv 或 markdown" }
        val includeArchived = optionalBooleanArg(args, "include_archived", false) ?: false
        val filter = parseFilter(args, trimQuery = true)

        val matched = ArrayList<JSONObject>()
        var openCount = 0
        var doneCount = 0
        var expenseTotal = BigDecimal.ZERO
        fun collect(source: JSONArray) {
            for (i in 0 until source.length()) {
                val item = source.getJSONObject(i)
                if (!matchesFilter(item, list, filter, today)) continue
                matched.add(item)
                if (item.optBoolean("done", false)) doneCount++ else openCount++
                expenseTotal += itemAmount(item)
            }
        }
        collect(items)
        if (includeArchived) {
            collect(loadArray(store, archiveKey(key)))
        }
        val scaledExpenseTotal = expenseTotal.setScale(2)

        val content: String
        val mimeType: String
        var exportedCount = 0
        var truncated = false
        if (format == "csv") {
            mimeType = "text/csv; charset=utf-8"
            val sb = StringBuilder(CSV_HEADER)
            var usedBytes = utf8Length(CSV_HEADER)
            for (item in matched) {
                val row = csvRow(item)
                val rowBytes = 1 + utf8Length(row)
                if (usedBytes + rowBytes > MAX_EXPORT_BYTES) {
                    truncated = true
                    break
                }
                sb.append('\n').append(row)
                usedBytes += rowBytes
                exportedCount++
            }
            content = sb.toString()
        } else {
            mimeType = "text/markdown; charset=utf-8"
            val totalCount = matched.size
            val footer = "\n\nTotal: $totalCount | Open: $openCount | Done: $doneCount | " +
                "Expenses: ${scaledExpenseTotal.toPlainString()}"
            val footerBytes = utf8Length(footer)
            val reserveTruncBytes = utf8Length(markdownTruncationNote(totalCount, totalCount))
            val sb = StringBuilder(MARKDOWN_HEADER)
            var usedBytes = utf8Length(MARKDOWN_HEADER)
            for (item in matched) {
                val row = markdownRow(item)
                val rowBytes = 1 + utf8Length(row)
                if (usedBytes + rowBytes + footerBytes + reserveTruncBytes > MAX_EXPORT_BYTES) {
                    truncated = true
                    break
                }
                sb.append('\n').append(row)
                usedBytes += rowBytes
                exportedCount++
            }
            sb.append(footer)
            if (truncated) {
                sb.append(markdownTruncationNote(exportedCount, totalCount))
            }
            content = sb.toString()
        }

        return JSONObject()
            .put("status", "success")
            .put("action", "export")
            .put("format", format)
            .put("mime_type", mimeType)
            .put("content", content)
            .put("row_count", exportedCount)
            .put("total_count", matched.size)
            .put("open_count", openCount)
            .put("done_count", doneCount)
            .put("expense_total", scaledExpenseTotal.toPlainString())
            .put("truncated", truncated)
            .put("byte_length", utf8Length(content))
    }

    fun execute(context: Context, plan: Boolean, args: JSONObject): JSONObject =
        execute(context, plan, args, LocalDate.now())

    fun execute(context: Context, plan: Boolean, args: JSONObject, today: LocalDate): JSONObject {
        if (Application.getProcessName()?.endsWith(":runtime") == true) {
            val uri = Uri.parse("content://${context.packageName}.runtime-settings")
            val response = checkNotNull(
                context.contentResolver.call(
                    uri,
                    RuntimeSettingsProvider.POCKET_LISTS_EXECUTE,
                    null,
                    Bundle().apply {
                        putBoolean("plan", plan)
                        putString("args", args.toString())
                        putLong("today", today.toEpochDay())
                    },
                ),
            ) { "Pocket lists owner unavailable" }
            return JSONObject(checkNotNull(response.getString("result")) { "Pocket lists owner returned no result" })
        }
        return executeLocally(context, plan, args, today)
    }

    @Synchronized
    internal fun executeLocally(context: Context, plan: Boolean, args: JSONObject, today: LocalDate): JSONObject {
        val key = if (plan) "plan" else "personal"
        val store = context.getSharedPreferences("wrist_lists", Context.MODE_PRIVATE)
        val items = loadArray(store, key)
        val list = if (plan) "plan" else (args.opt("list") as? String).orEmpty()
        require(plan || list.isEmpty() || list in lists) { "未知清单" }
        val action = args.getString("action")
        val result = JSONObject().put("status", "success")
        when (action) {
            "spending" -> {
                require(!plan && (list.isEmpty() || list == "expenses")) { "仅支持支出清单" }
                return spending(items, loadArray(store, archiveKey(key)), args)
            }
            "undo" -> return performUndo(store, key, items)
            "archive_completed" -> return archiveCompleted(store, key, plan, items, list)
            "list_archived" -> return listArchived(store, key, plan, list, args, today)
            "template_save" -> return templateSave(store, key, plan, items, list, args)
            "template_list" -> return templateList(store, key)
            "template_remove" -> return templateRemove(store, key, args)
            "template_apply" -> return templateApply(store, key, plan, items, list, args)
            "export" -> return exportItems(store, key, items, list, args, today)
            "complete_many", "reopen_many" -> {
                val ids = requireNotNull(args.optJSONArray("ids")) { "需要条目 id 数组" }
                require(ids.length() in 1..BATCH_LIMIT) { "每次操作 1 至 10 条" }
                val requested = (0 until ids.length()).map { ids.opt(it) as? String }.toSet()
                require(requested.size == ids.length() && requested.none { it.isNullOrBlank() }) { "id 为空或重复" }
                val matches = (0 until items.length()).map { idx -> IndexedItem(idx, items.getJSONObject(idx)) }
                    .filter { inScope(it.item, list) && it.item.getString("id") in requested }
                require(matches.size == requested.size && matches.map { it.item.getString("id") }.toSet() == requested) {
                    "请先核对条目及所属清单"
                }
                val done = action == "complete_many"
                val changes = matches.filter { it.item.optBoolean("done", false) != done }
                if (changes.isNotEmpty()) {
                    val undoChanges = JSONArray()
                    changes.forEach { indexed ->
                        val before = cloneJson(indexed.item)
                        indexed.item.put("done", done)
                        undoChanges.put(
                            makeChange(
                                id = indexed.item.getString("id"),
                                before = before,
                                beforeIndex = indexed.index,
                                after = cloneJson(indexed.item),
                            )
                        )
                    }
                    val undo = loadArray(store, undoKey(key))
                    pushUndo(undo, action, undoChanges)
                    check(
                        store.edit()
                            .putString(key, items.toString())
                            .putString(undoKey(key), undo.toString())
                            .commit()
                    ) { "无法保存清单" }
                }
                return result.put("action", action).put("done", done).put("changed_count", changes.size)
                    .put("matched_count", matches.size)
            }
            "list" -> {
                val filter = parseFilter(args, trimQuery = false)
                val includeArchived = optionalBooleanArg(args, "include_archived", false) ?: false
                val offset = args.optInt("offset", 0)
                require(offset >= 0)
                val page = JSONArray()
                var count = 0
                var activeTotal = BigDecimal.ZERO
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (!matchesFilter(item, list, filter, today)) continue
                    if (count++ >= offset && page.length() < PAGE_LIMIT) page.put(itemView(item))
                    activeTotal += itemAmount(item)
                }
                val scaledActiveTotal = activeTotal.setScale(2)
                if (!plan && list == "expenses") {
                    val archived = loadArray(store, archiveKey(key))
                    val archivedTotal = sumExpenses(
                        (0 until archived.length()).asSequence()
                            .map { archived.getJSONObject(it) }
                            .filter { matchesFilter(it, list, filter, today) }
                    )
                    val combinedTotal = (scaledActiveTotal + archivedTotal).setScale(2)
                    result
                        .put("total", (if (includeArchived) combinedTotal else scaledActiveTotal).toPlainString())
                        .put("active_total", scaledActiveTotal.toPlainString())
                        .put("archived_total", archivedTotal.toPlainString())
                        .put("include_archived", includeArchived)
                }
                return result.put("items", page).put("count", count).put("offset", offset)
            }
            "search" -> {
                val filter = parseFilter(args, trimQuery = true)
                val offset = args.optInt("offset", 0)
                require(offset >= 0)
                val page = JSONArray()
                var totalCount = 0
                var matchedCount = 0
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (!inScope(item, list)) continue
                    totalCount++
                    if (!matchesFilter(item, list, filter, today)) continue
                    if (matchedCount++ >= offset && page.length() < PAGE_LIMIT) page.put(itemView(item))
                }
                return result
                    .put("action", action)
                    .put("query", filter.query)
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
                val undoChanges = JSONArray()
                for (group in groups.values) {
                    if (group.size < 2) continue
                    val earliest = group.sortedWith(
                        compareBy<IndexedItem> { it.item.optLong("created_ms", Long.MAX_VALUE) }
                            .thenBy { it.index }
                    ).first()
                    val mergedDone = group.any { it.item.optBoolean("done", false) }
                    val mergedItem = cloneJson(earliest.item).put("done", mergedDone)
                    keptOverrides[earliest.index] = mergedItem
                    if (earliest.item.optBoolean("done", false) != mergedDone) {
                        undoChanges.put(
                            makeChange(
                                id = earliest.item.getString("id"),
                                before = cloneJson(earliest.item),
                                beforeIndex = earliest.index,
                                after = cloneJson(mergedItem),
                            )
                        )
                    }
                    for (member in group) {
                        if (member.index != earliest.index) {
                            droppedIndices.add(member.index)
                            undoChanges.put(
                                makeChange(
                                    id = member.item.getString("id"),
                                    before = cloneJson(member.item),
                                    beforeIndex = member.index,
                                    after = null,
                                )
                            )
                        }
                    }
                }
                val mergedCount = droppedIndices.size
                if (mergedCount > 0) {
                    val mergedItems = JSONArray()
                    for (i in 0 until items.length()) {
                        if (i in droppedIndices) continue
                        mergedItems.put(keptOverrides[i] ?: items.getJSONObject(i))
                    }
                    val undo = loadArray(store, undoKey(key))
                    pushUndo(undo, action, undoChanges)
                    check(
                        store.edit()
                            .putString(key, mergedItems.toString())
                            .putString(undoKey(key), undo.toString())
                            .commit()
                    ) { "无法保存清单" }
                }
                return result
                    .put("action", action)
                    .put("merged_count", mergedCount)
                    .put("remaining_count", scopedCount - mergedCount)
            }
        }
        var mutated = true
        val undoChanges = JSONArray()
        val item = if (action == "add") {
            require(items.length() < LIMIT) { "已满 100 条，请先整理旧记录" }
            val text = validatedText(args)
            val entryList = list.ifEmpty { "todo" }
            val priority = parsePriorityArg(args, allowDefault = true)
            val tags = parseTagsArg(args)
            val dueDate = parseDueDateArg(args)
            val entry = JSONObject().put("id", UUID.randomUUID().toString())
                .put("list", entryList).put("text", text)
                .put("created_ms", System.currentTimeMillis()).put("done", false)
                .put("priority", priority)
            if (entryList == "expenses") entry.put("amount", validatedAmount(args))
            if (tags.isNotEmpty()) entry.put("tags", JSONArray(tags))
            if (dueDate != null) entry.put("dueDate", dueDate)
            val insertIndex = items.length()
            items.put(entry)
            undoChanges.put(
                makeChange(
                    id = entry.getString("id"),
                    before = null,
                    beforeIndex = insertIndex,
                    after = cloneJson(entry),
                )
            )
            entry
        } else {
            val id = args.getString("id")
            val index = (0 until items.length()).firstOrNull { items.getJSONObject(it).getString("id") == id }
                ?: error("找不到指定条目")
            val entry = items.getJSONObject(index)
            require(list.isEmpty() || entry.getString("list") == list) { "条目不属于指定清单" }
            val before = cloneJson(entry)
            when (action) {
                "edit" -> {
                    val hasAny = args.has("text") || args.has("amount") ||
                        args.has("tags") || args.has("priority") || args.has("dueDate")
                    require(hasAny) { "需要新内容、金额、标签、优先级或截止日期" }
                    if (args.has("amount")) {
                        require(!plan && entry.getString("list") == "expenses") { "只有支出可修改金额" }
                        entry.put("amount", validatedAmount(args))
                    }
                    if (args.has("text")) entry.put("text", validatedText(args))
                    if (args.has("priority")) {
                        val priority = if (args.isNull("priority")) DEFAULT_PRIORITY
                        else parsePriorityArg(args, allowDefault = false)
                        entry.put("priority", priority)
                    }
                    if (args.has("tags")) {
                        if (args.isNull("tags")) {
                            entry.remove("tags")
                        } else {
                            val tags = parseTagsArg(args)
                            if (tags.isEmpty()) entry.remove("tags") else entry.put("tags", JSONArray(tags))
                        }
                    }
                    if (args.has("dueDate")) {
                        val dueDate = parseDueDateArg(args)
                        if (dueDate == null) entry.remove("dueDate") else entry.put("dueDate", dueDate)
                    }
                    mutated = !jsonItemsEqual(before, entry)
                    if (mutated) {
                        undoChanges.put(
                            makeChange(id = id, before = before, beforeIndex = index, after = cloneJson(entry))
                        )
                    }
                }
                "move" -> {
                    val target = args.optString("target_list")
                    require(!plan && entry.getString("list") in movableLists && target in movableLists) {
                        "仅可在待办、购物和笔记间移动"
                    }
                    mutated = target != entry.getString("list")
                    entry.put("list", target)
                    result.put("list", target)
                    if (mutated) {
                        undoChanges.put(
                            makeChange(id = id, before = before, beforeIndex = index, after = cloneJson(entry))
                        )
                    }
                }
                "complete", "reopen" -> {
                    val done = action == "complete"
                    mutated = entry.optBoolean("done", false) != done
                    entry.put("done", done)
                    if (mutated) {
                        undoChanges.put(
                            makeChange(id = id, before = before, beforeIndex = index, after = cloneJson(entry))
                        )
                    }
                }
                "remove" -> {
                    items.remove(index)
                    undoChanges.put(makeChange(id = id, before = before, beforeIndex = index, after = null))
                }
                else -> error("未知清单操作")
            }
            entry
        }
        if (mutated) {
            val undo = loadArray(store, undoKey(key))
            pushUndo(undo, action, undoChanges)
            check(
                store.edit()
                    .putString(key, items.toString())
                    .putString(undoKey(key), undo.toString())
                    .commit()
            ) { "无法保存清单" }
        }
        result
            .put("id", item.getString("id"))
            .put("done", item.optBoolean("done", false))
            .put("action", action)
        if (action == "add" || action == "edit") {
            result.put("priority", itemPriority(item))
            result.put("tags", JSONArray(itemTags(item)))
            val due = itemDueDate(item)
            if (due != null) result.put("dueDate", due)
        }
        return result
    }
}
