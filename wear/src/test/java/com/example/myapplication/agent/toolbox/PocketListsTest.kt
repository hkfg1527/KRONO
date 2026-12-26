package com.example.myapplication.agent.toolbox

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Method
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PocketListsTest {

    private lateinit var app: Application
    private lateinit var prefs: SharedPreferences
    private lateinit var countingContext: CountingContext

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        countingContext = CountingContext(app)
    }

    @Test
    fun addListCompleteReopenRemoveCompatibilityAndStoreIsolation() {
        val added = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "shopping")
                .put("text", "  牛奶  "),
        )
        assertEquals("success", added.getString("status"))
        assertEquals("add", added.getString("action"))
        assertFalse(added.getBoolean("done"))
        val id = added.getString("id")

        assertThrowsIllegalState {
            PocketLists.execute(
                countingContext,
                plan = true,
                JSONObject().put("action", "complete").put("id", id),
            )
        }

        val completed = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "complete").put("id", id),
        )
        assertTrue(completed.getBoolean("done"))
        assertEquals("complete", completed.getString("action"))

        val reopened = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "reopen").put("id", id),
        )
        assertFalse(reopened.getBoolean("done"))
        assertEquals("reopen", reopened.getString("action"))

        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "add").put("list", "expenses").put("text", "早餐").put("amount", "0.10"),
        )
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "add").put("list", "expenses").put("text", "午餐").put("amount", "0.20"),
        )
        val expenses = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "expenses"),
        )
        assertEquals("0.30", expenses.getString("total"))
        assertEquals(2, expenses.getInt("count"))

        val removed = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "remove").put("id", id),
        )
        assertEquals("remove", removed.getString("action"))
        assertEquals(
            0,
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "list").put("list", "shopping"),
            ).getInt("count"),
        )

        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "add").put("list", "unknown").put("text", "x"),
            )
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "add").put("list", "notes").put("text", "   "),
            )
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "add").put("list", "expenses").put("text", "bad").put("amount", "0.001"),
            )
        }
        assertThrowsIllegalState {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "bogus").put("id", id),
            )
        }
    }

    @Test
    fun searchFiltersCaseInsensitivelyWithTrimmedQueryAndIncludeDone() {
        seed(
            "personal",
            item("1", "shopping", "Buy Milk", 100L, done = false),
            item("2", "shopping", "almond milk", 200L, done = true),
            item("3", "shopping", "Whole Wheat Bread", 300L, done = false),
            item("4", "todo", "Drink milk", 400L, done = false),
        )
        seed(
            "plan",
            item("p1", "plan", "Verify Milk Check", 100L, done = false),
            item("p2", "plan", "Milk Archive", 200L, done = true),
        )
        countingContext.resetCounts()

        val allMatches = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "search").put("list", "shopping").put("query", "  mIlK  "),
        )
        assertEquals("success", allMatches.getString("status"))
        assertEquals("search", allMatches.getString("action"))
        assertEquals("mIlK", allMatches.getString("query"))
        assertEquals(3, allMatches.getInt("total_count"))
        assertEquals(2, allMatches.getInt("matched_count"))
        assertEquals(listOf("1", "2"), itemIds(allMatches.getJSONArray("items")))

        val openOnly = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "search")
                .put("list", "shopping")
                .put("query", "  MILK ")
                .put("include_done", false),
        )
        assertEquals(3, openOnly.getInt("total_count"))
        assertEquals(1, openOnly.getInt("matched_count"))
        assertEquals(listOf("1"), itemIds(openOnly.getJSONArray("items")))

        val noMatch = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "search").put("list", "shopping").put("query", "coffee"),
        )
        assertEquals("coffee", noMatch.getString("query"))
        assertEquals(3, noMatch.getInt("total_count"))
        assertEquals(0, noMatch.getInt("matched_count"))
        assertEquals(0, noMatch.getJSONArray("items").length())

        val planOpenOnly = PocketLists.execute(
            countingContext,
            plan = true,
            JSONObject().put("action", "search").put("query", "milk").put("include_done", false),
        )
        assertEquals(2, planOpenOnly.getInt("total_count"))
        assertEquals(1, planOpenOnly.getInt("matched_count"))
        assertEquals(listOf("p1"), itemIds(planOpenOnly.getJSONArray("items")))

        assertEquals(0, countingContext.editCount)
        assertEquals(0, countingContext.commitCount)
    }

    @Test
    fun searchBlankAndNullQueryReturnsBoundedList() {
        val entries = (1..12).map { idx ->
            item("id-$idx", "todo", "Task $idx", idx * 100L, done = idx > 10)
        }
        seed("personal", *entries.toTypedArray())
        countingContext.resetCounts()

        val blankQuery = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "search").put("query", "   \t  "),
        )
        assertEquals("", blankQuery.getString("query"))
        assertEquals(12, blankQuery.getInt("total_count"))
        assertEquals(12, blankQuery.getInt("matched_count"))
        assertEquals(10, blankQuery.getJSONArray("items").length())

        val secondPage = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "search").put("query", "").put("offset", 10),
        )
        assertEquals(12, secondPage.getInt("total_count"))
        assertEquals(12, secondPage.getInt("matched_count"))
        assertEquals(listOf("id-11", "id-12"), itemIds(secondPage.getJSONArray("items")))

        val nullFields = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "search")
                .put("query", JSONObject.NULL)
                .put("include_done", JSONObject.NULL),
        )
        assertEquals("", nullFields.getString("query"))
        assertEquals(12, nullFields.getInt("matched_count"))
        assertEquals(10, nullFields.getJSONArray("items").length())

        val openBlank = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "search").put("query", "").put("include_done", false),
        )
        assertEquals(12, openBlank.getInt("total_count"))
        assertEquals(10, openBlank.getInt("matched_count"))
        assertEquals(10, openBlank.getJSONArray("items").length())

        assertEquals(0, countingContext.editCount)
        assertEquals(0, countingContext.commitCount)
    }

    @Test
    fun mergeDuplicatesNormalizesWhitespaceCasePreservesDoneAndEarliestIdentity() {
        seed(
            "personal",
            item("late-open", "todo", "  Buy   Milk  ", 2_000L, done = false),
            item("other", "todo", "Walk dog", 1_500L, done = false),
            item("early-open", "todo", "buy milk", 1_000L, done = false),
            item("latest-done", "todo", "BUY\tMILK", 3_000L, done = true),
        )
        countingContext.resetCounts()

        val merged = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "merge_duplicates"),
        )
        assertEquals("success", merged.getString("status"))
        assertEquals("merge_duplicates", merged.getString("action"))
        assertEquals(2, merged.getInt("merged_count"))
        assertEquals(2, merged.getInt("remaining_count"))
        assertEquals(1, countingContext.editCount)
        assertEquals(1, countingContext.commitCount)

        val listed = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list"),
        ).getJSONArray("items")
        assertEquals(2, listed.length())
        assertEquals("other", listed.getJSONObject(0).getString("id"))
        assertFalse(listed.getJSONObject(0).getBoolean("done"))

        val keptMilk = listed.getJSONObject(1)
        assertEquals("early-open", keptMilk.getString("id"))
        assertEquals(1_000L, keptMilk.getLong("created_ms"))
        assertEquals("buy milk", keptMilk.getString("text"))
        assertTrue(keptMilk.getBoolean("done"))

        val summary = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "summary"),
        )
        assertEquals(2, summary.getInt("total_count"))
        assertEquals(1, summary.getInt("open_count"))
        assertEquals(1, summary.getInt("done_count"))
        assertEquals(0, summary.getInt("duplicate_group_count"))
    }

    @Test
    fun mergeDuplicatesIsNoOpWithoutMutationWhenNoDuplicatesExist() {
        seed(
            "personal",
            item("t1", "todo", "Milk", 100L, done = false),
            item("s1", "shopping", "milk", 200L, done = false),
            item("e1", "expenses", "早餐", 300L, done = false, amount = "0.10"),
            item("e2", "expenses", "早餐", 400L, done = false, amount = "0.20"),
        )
        countingContext.resetCounts()

        val result = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "merge_duplicates"),
        )
        assertEquals("success", result.getString("status"))
        assertEquals("merge_duplicates", result.getString("action"))
        assertEquals(0, result.getInt("merged_count"))
        assertEquals(4, result.getInt("remaining_count"))
        assertEquals(0, countingContext.editCount)
        assertEquals(0, countingContext.commitCount)
    }

    @Test
    fun mergeDuplicatesSupportsPlanScopedPersonalAndExpenseAmounts() {
        seed(
            "plan",
            item("p1", "plan", "Ship   Build", 100L, done = false),
            item("p2", "plan", "ship build", 200L, done = true),
        )
        seed(
            "personal",
            item("s1", "shopping", "Eggs", 100L, done = false),
            item("s2", "shopping", "  eggs  ", 200L, done = false),
            item("t1", "todo", "Read", 100L, done = false),
            item("t2", "todo", "read", 200L, done = false),
            item("e1", "expenses", "早餐", 100L, done = false, amount = "0.10"),
            item("e2", "expenses", "  早餐 ", 200L, done = true, amount = "0.10"),
            item("e3", "expenses", "早餐", 300L, done = false, amount = "0.20"),
        )
        countingContext.resetCounts()

        val planMerged = PocketLists.execute(
            countingContext,
            plan = true,
            JSONObject().put("action", "merge_duplicates"),
        )
        assertEquals(1, planMerged.getInt("merged_count"))
        assertEquals(1, planMerged.getInt("remaining_count"))
        val planItems = PocketLists.execute(
            countingContext,
            plan = true,
            JSONObject().put("action", "list"),
        ).getJSONArray("items")
        assertEquals("p1", planItems.getJSONObject(0).getString("id"))
        assertTrue(planItems.getJSONObject(0).getBoolean("done"))

        val shoppingMerged = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "merge_duplicates").put("list", "shopping"),
        )
        assertEquals(1, shoppingMerged.getInt("merged_count"))
        assertEquals(1, shoppingMerged.getInt("remaining_count"))
        assertEquals(
            2,
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "list").put("list", "todo"),
            ).getInt("count"),
        )

        val expenseMerged = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "merge_duplicates").put("list", "expenses"),
        )
        assertEquals(1, expenseMerged.getInt("merged_count"))
        assertEquals(2, expenseMerged.getInt("remaining_count"))
        val expenses = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "expenses"),
        )
        assertEquals("0.30", expenses.getString("total"))
        assertEquals(2, expenses.getInt("count"))
    }

    @Test
    fun summaryReportsCountsDuplicateGroupsAndBoundedRecentOpenWithoutMutating() {
        val empty = PocketLists.execute(
            countingContext,
            plan = true,
            JSONObject().put("action", "summary"),
        )
        assertEquals("success", empty.getString("status"))
        assertEquals("summary", empty.getString("action"))
        assertEquals(0, empty.getInt("total_count"))
        assertEquals(0, empty.getInt("open_count"))
        assertEquals(0, empty.getInt("done_count"))
        assertEquals(0, empty.getInt("duplicate_group_count"))
        assertEquals(0, empty.getJSONArray("recent_open").length())

        seed(
            "personal",
            item("0", "todo", "Alpha", 100L, done = false),
            item("1", "todo", "  alpha  ", 200L, done = true),
            item("2", "todo", "Beta", 300L, done = false),
            item("3", "todo", "Gamma", 400L, done = false),
            item("4", "todo", "Delta", 500L, done = false),
            item("5", "todo", "Epsilon", 600L, done = false),
            item("6", "todo", "Zeta", 700L, done = false),
            item("7", "todo", "zeta", 700L, done = false),
            item("8", "todo", "DoneOnly", 800L, done = true),
        )
        countingContext.resetCounts()

        val summary = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "summary"),
        )
        assertEquals("success", summary.getString("status"))
        assertEquals("summary", summary.getString("action"))
        assertEquals(9, summary.getInt("total_count"))
        assertEquals(7, summary.getInt("open_count"))
        assertEquals(2, summary.getInt("done_count"))
        assertEquals(2, summary.getInt("duplicate_group_count"))
        assertEquals(
            listOf("zeta", "Zeta", "Epsilon", "Delta", "Gamma"),
            strings(summary.getJSONArray("recent_open")),
        )
        assertEquals(0, countingContext.editCount)
        assertEquals(0, countingContext.commitCount)
    }

    @Test
    fun summaryRespectsExpensesAmountAndPlanScope() {
        seed(
            "personal",
            item("e1", "expenses", "早餐", 100L, done = false, amount = "0.10"),
            item("e2", "expenses", "  早餐 ", 200L, done = true, amount = "0.10"),
            item("e3", "expenses", "早餐", 300L, done = false, amount = "0.20"),
            item("t1", "todo", "Other", 400L, done = false),
        )
        seed(
            "plan",
            item("p1", "plan", "Step 1", 100L, done = true),
            item("p2", "plan", "step   1", 200L, done = false),
        )
        countingContext.resetCounts()

        val expenseSummary = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "summary").put("list", "expenses"),
        )
        assertEquals(3, expenseSummary.getInt("total_count"))
        assertEquals(2, expenseSummary.getInt("open_count"))
        assertEquals(1, expenseSummary.getInt("done_count"))
        assertEquals(1, expenseSummary.getInt("duplicate_group_count"))
        assertEquals(listOf("早餐", "早餐"), strings(expenseSummary.getJSONArray("recent_open")))

        val planSummary = PocketLists.execute(
            countingContext,
            plan = true,
            JSONObject().put("action", "summary"),
        )
        assertEquals(2, planSummary.getInt("total_count"))
        assertEquals(1, planSummary.getInt("open_count"))
        assertEquals(1, planSummary.getInt("done_count"))
        assertEquals(1, planSummary.getInt("duplicate_group_count"))
        assertEquals(listOf("step   1"), strings(planSummary.getJSONArray("recent_open")))

        assertEquals(0, countingContext.editCount)
        assertEquals(0, countingContext.commitCount)
    }

    @Test
    fun editsAndMovesAreScopedAndDoNotLoseMoneyOrCompletionState() {
        seed("personal", item("a", "notes", "Bread", 3, true), item("b", "expenses", "Milk", 5, false, "1.00"))
        fun act(json: String) = PocketLists.execute(countingContext, false, JSONObject(json))
        val original = prefs.getString("personal", null)
        assertThrowsIllegalArgument { act("""{"action":"edit","id":"b","text":"Other","amount":"-1"}""") }
        assertThrowsIllegalArgument { act("""{"action":"move","id":"b","target_list":"notes"}""") }
        assertThrowsIllegalArgument { act("""{"action":"edit","id":"a","amount":"1.23"}""") }
        assertThrowsIllegalArgument { act("""{"action":"edit","id":"a","list":"shopping","text":"bad"}""") }
        assertEquals(original, prefs.getString("personal", null))
        act("""{"action":"edit","id":"b","amount":"2.5"}""")
        act("""{"action":"edit","id":"a","text":"Toast"}""")
        act("""{"action":"move","id":"a","target_list":"shopping"}""")
        val row = act("""{"action":"list","list":"shopping"}""").getJSONArray("items").getJSONObject(0)
        assertEquals("Toast", row.getString("text"))
        assertEquals("a", row.getString("id"))
        assertEquals(3L, row.getLong("created_ms"))
        assertTrue(row.getBoolean("done"))
        assertEquals("2.50", act("""{"action":"list","list":"expenses"}""").getString("total"))
    }

    @Test
    fun batchesAreAtomicScopedAndIdempotentInBothStores() {
        for (plan in listOf(false, true)) {
            val list = if (plan) "plan" else "todo"
            seed(if (plan) "plan" else "personal", item("a", list, "A", 1, false), item("b", list, "B", 2, false))
            countingContext.resetCounts()
            fun batch(action: String, second: String) = PocketLists.execute(countingContext, plan,
                JSONObject().put("action", action).put("ids", JSONArray(listOf("a", second))))
            assertThrowsIllegalArgument { batch("complete_many", "missing") }
            assertThrowsIllegalArgument { batch("complete_many", "a") }
            assertEquals(0, countingContext.editCount)
            assertEquals(2, batch("complete_many", "b").getInt("changed_count"))
            assertEquals(0, batch("complete_many", "b").getInt("changed_count"))
            assertEquals(1, countingContext.commitCount)
            assertEquals(2, batch("reopen_many", "b").getInt("changed_count"))
            assertEquals(2, countingContext.commitCount)
        }
    }

    @Test
    fun expensesGroupByNormalizedNameAndUseExactTotalsBeforePagination() {
        seed("personal", item("a", "expenses", "Tea", 1, true, "0.10"),
            item("b", "expenses", " tea ", 2, false, "0.20"), item("c", "expenses", "Cake", 3, false, "0.50"),
            item("d", "todo", "Tea", 4, false))
        val args = JSONObject().put("action", "spending").put("offset", 1)
        val report = PocketLists.execute(countingContext, false, args)
        assertEquals("0.80", report.getString("total"))
        assertEquals(2, report.getInt("group_count"))
        val group = report.getJSONArray("groups").getJSONObject(0)
        assertEquals("0.30", group.getString("total"))
        assertEquals(2, group.getInt("count"))
        assertThrowsIllegalArgument { PocketLists.execute(countingContext, true, args) }
        assertEquals(0, countingContext.editCount)
    }

    @Test
    fun watchToolsSchemaExposesSearchMergeDuplicatesAndSummary() {
        val defs = WatchTools.definitions { true }.associateBy { it.name }
        for (name in listOf("personal", "plan")) {
            val schema = defs.getValue(name).parametersSchema
            val required = strings(schema.getJSONArray("required"))
            assertEquals(listOf("action"), required)
            val props = schema.getJSONObject("properties")
            val actions = strings(props.getJSONObject("action").getJSONArray("enum")).toSet()
            assertEquals(
                setOf("add", "list", "search", "merge_duplicates", "summary", "complete", "reopen", "remove",
                    "edit", "complete_many", "reopen_many") +
                    if (name == "personal") setOf("move", "spending") else emptySet<String>(),
                actions,
            )
            assertEquals("array", props.getJSONObject("ids").getString("type"))
            assertEquals(name == "personal", props.has("target_list"))
            assertEquals("string", props.getJSONObject("query").getString("type"))
            assertEquals("boolean", props.getJSONObject("include_done").getString("type"))
            if (name == "personal") {
                assertTrue(props.has("list"))
                assertTrue(props.has("amount"))
            } else {
                assertFalse(props.has("list"))
                assertFalse(props.has("amount"))
            }
        }
    }

    private fun seed(key: String, vararg items: JSONObject) {
        val array = JSONArray()
        items.forEach { array.put(it) }
        assertTrue(prefs.edit().putString(key, array.toString()).commit())
    }

    private fun item(
        id: String,
        list: String,
        text: String,
        createdMs: Long,
        done: Boolean,
        amount: String? = null,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("list", list)
        .put("text", text)
        .put("created_ms", createdMs)
        .put("done", done)
        .apply { amount?.let { put("amount", it) } }

    private fun itemIds(items: JSONArray): List<String> =
        (0 until items.length()).map { items.getJSONObject(it).getString("id") }

    private fun strings(array: JSONArray): List<String> =
        (0 until array.length()).map { array.getString(it) }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    private fun assertThrowsIllegalState(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalStateException")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    private class CountingContext(base: Context) : ContextWrapper(base) {
        var editCount = 0
        var commitCount = 0

        fun resetCounts() {
            editCount = 0
            commitCount = 0
        }

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            return Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                if (method.name == "edit") {
                    editCount++
                    wrapEditor(delegate.edit())
                } else {
                    invokeDelegate(delegate, method, args)
                }
            } as SharedPreferences
        }

        private fun wrapEditor(editor: SharedPreferences.Editor): SharedPreferences.Editor {
            lateinit var proxy: SharedPreferences.Editor
            proxy = Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, args ->
                if (method.name == "commit") {
                    commitCount++
                    editor.commit()
                } else {
                    val result = invokeDelegate(editor, method, args)
                    if (result === editor) proxy else result
                }
            } as SharedPreferences.Editor
            return proxy
        }

        private fun invokeDelegate(
            target: Any,
            method: Method,
            args: Array<out Any?>?,
        ): Any? = if (args == null) method.invoke(target) else method.invoke(target, *args)
    }

    companion object {
        private const val PREFS_NAME = "wrist_lists"
    }
}
