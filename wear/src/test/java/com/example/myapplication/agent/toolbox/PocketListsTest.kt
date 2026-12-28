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
import java.time.LocalDate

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
                    "edit", "complete_many", "reopen_many", "archive_completed", "list_archived",
                    "template_save", "template_list", "template_remove", "template_apply", "export") +
                    if (name == "personal") setOf("move", "spending") else emptySet<String>(),
                actions,
            )
            assertEquals("array", props.getJSONObject("ids").getString("type"))
            assertEquals(name == "personal", props.has("target_list"))
            assertEquals("string", props.getJSONObject("query").getString("type"))
            assertEquals("boolean", props.getJSONObject("include_done").getString("type"))
            assertEquals("string", props.getJSONObject("name").getString("type"))
            assertEquals("string", props.getJSONObject("format").getString("type"))
            assertEquals(PocketLists.exportFormats, strings(props.getJSONObject("format").getJSONArray("enum")))
            assertEquals("boolean", props.getJSONObject("done").getString("type"))
            assertEquals(PocketLists.priorities, strings(props.getJSONObject("priority").getJSONArray("enum")))
            assertEquals(PocketLists.dueFilters, strings(props.getJSONObject("dueFilter").getJSONArray("enum")))
            assertTrue(props.has("tag"))
            assertEquals("boolean", props.getJSONObject("include_archived").getString("type"))
            if (name == "personal") {
                assertTrue(props.has("list"))
                assertTrue(props.has("amount"))
            } else {
                assertFalse(props.has("list"))
                assertFalse(props.has("amount"))
            }
        }
    }

    @Test
    fun tagsAndPrioritySanitizeValidateDefaultAndFilterCleanly() {
        seed(
            "personal",
            item("legacy", "todo", "Old legacy item", 10L, done = false),
        )
        countingContext.resetCounts()
        val legacyListed = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "todo"),
        ).getJSONArray("items").getJSONObject(0)
        assertEquals("normal", legacyListed.getString("priority"))
        assertEquals(emptyList<String>(), strings(legacyListed.getJSONArray("tags")))
        assertEquals(0, countingContext.editCount)
        assertEquals(0, countingContext.commitCount)

        val longTag = "a".repeat(40)
        val added = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Prepare release")
                .put("priority", "  HIGH  ")
                .put("tags", JSONArray(listOf("  #Work ", "WORK", "urgent\tnow", "   ", longTag))),
        )
        val highId = added.getString("id")
        assertEquals("high", added.getString("priority"))
        assertEquals(listOf("work", "urgent now", "a".repeat(PocketLists.MAX_TAG_LENGTH)), strings(added.getJSONArray("tags")))

        val lowItem = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Clean desk")
                .put("priority", "low")
                .put("tags", JSONArray(listOf("home"))),
        )
        val lowId = lowItem.getString("id")
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "complete").put("id", lowId),
        )

        val beforeInvalid = prefs.getString("personal", null)
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "add")
                    .put("list", "todo")
                    .put("text", "Too many tags")
                    .put("tags", JSONArray(listOf("t1", "t2", "t3", "t4", "t5", "t6", "t7"))),
            )
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "add")
                    .put("list", "todo")
                    .put("text", "Bad priority")
                    .put("priority", "urgent"),
            )
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "add")
                    .put("list", "todo")
                    .put("text", "Non-array tags")
                    .put("tags", "work"),
            )
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "add")
                    .put("list", "todo")
                    .put("text", "Non-string tag element")
                    .put("tags", JSONArray(listOf("ok", 123))),
            )
        }
        assertEquals(beforeInvalid, prefs.getString("personal", null))

        val filteredList = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "list")
                .put("list", "todo")
                .put("tag", "#WORK")
                .put("priority", "high")
                .put("done", false),
        )
        assertEquals(1, filteredList.getInt("count"))
        assertEquals(listOf(highId), itemIds(filteredList.getJSONArray("items")))

        val filteredSearch = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "search")
                .put("list", "todo")
                .put("priority", "low")
                .put("done", true),
        )
        assertEquals(3, filteredSearch.getInt("total_count"))
        assertEquals(1, filteredSearch.getInt("matched_count"))
        assertEquals(listOf(lowId), itemIds(filteredSearch.getJSONArray("items")))

        val cleared = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "edit")
                .put("id", highId)
                .put("tags", JSONArray())
                .put("priority", JSONObject.NULL),
        )
        assertEquals("normal", cleared.getString("priority"))
        assertEquals(emptyList<String>(), strings(cleared.getJSONArray("tags")))
    }

    @Test
    fun dueDateValidatesStrictlyAndCombinesWithTagAndPriorityFilters() {
        val today = LocalDate.of(2026, 12, 26)
        val overdueWorkId = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Submit tax")
                .put("priority", "high")
                .put("tags", JSONArray(listOf("work")))
                .put("dueDate", "2026-12-20"),
            today = today,
        ).getString("id")
        val overdueDoneId = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Already paid bill")
                .put("priority", "high")
                .put("tags", JSONArray(listOf("work")))
                .put("dueDate", "2026-12-19"),
            today = today,
        ).getString("id")
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "complete").put("id", overdueDoneId),
            today = today,
        )
        val dueTodayId = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Ship patch")
                .put("dueDate", "2026-12-26"),
            today = today,
        ).getString("id")
        val upcomingId = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Plan trip")
                .put("dueDate", "2026-12-30"),
            today = today,
        ).getString("id")
        val upcomingDoneId = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Pre-booked hotel")
                .put("dueDate", "2026-12-31"),
            today = today,
        ).getString("id")
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "complete").put("id", upcomingDoneId),
            today = today,
        )
        val leapYearId = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "todo")
                .put("text", "Leap check")
                .put("dueDate", "2024-02-29"),
            today = LocalDate.of(2024, 2, 28),
        ).getString("id")

        val snapshotBeforeBadDates = prefs.getString("personal", null)
        for (badDate in listOf("2026-02-30", "2026-02-29", "2026-13-01", "2026-04-31", "2026-2-5", "2026-02-30T00:00", "invalid")) {
            assertThrowsIllegalArgument {
                PocketLists.execute(
                    countingContext,
                    plan = false,
                    JSONObject()
                        .put("action", "add")
                        .put("list", "todo")
                        .put("text", "Bad date")
                        .put("dueDate", badDate),
                    today = today,
                )
            }
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "edit")
                    .put("id", dueTodayId)
                    .put("dueDate", "2026-02-30"),
                today = today,
            )
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "search").put("dueFilter", "next_week"),
                today = today,
            )
        }
        assertEquals(snapshotBeforeBadDates, prefs.getString("personal", null))

        val combinedOverdue = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "search")
                .put("list", "todo")
                .put("tag", "work")
                .put("priority", "high")
                .put("dueFilter", "overdue"),
            today = today,
        )
        assertEquals(listOf(overdueWorkId), itemIds(combinedOverdue.getJSONArray("items")))

        val todayItems = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "todo").put("dueFilter", "today"),
            today = today,
        )
        assertEquals(listOf(dueTodayId), itemIds(todayItems.getJSONArray("items")))

        val upcomingItems = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "todo").put("dueFilter", "upcoming"),
            today = today,
        )
        assertEquals(listOf(upcomingId), itemIds(upcomingItems.getJSONArray("items")))

        val anyItems = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "todo").put("dueFilter", "any"),
            today = today,
        )
        assertEquals(6, anyItems.getInt("count"))

        val clearedDue = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "edit").put("id", leapYearId).put("dueDate", ""),
            today = today,
        )
        assertFalse(clearedDue.has("dueDate"))
    }

    @Test
    fun templatesSaveListApplyWithFreshUncheckedIdsRespectCapAndIsolateStores() {
        val src1 = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "shopping")
                .put("text", "Milk")
                .put("priority", "high")
                .put("tags", JSONArray(listOf("dairy"))),
        ).getString("id")
        val src2 = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "shopping")
                .put("text", "Eggs"),
        ).getString("id")
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "complete").put("id", src1),
        )
        val expId = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "add")
                .put("list", "expenses")
                .put("text", "Coffee")
                .put("amount", "15.50"),
        ).getString("id")

        val saved = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "template_save")
                .put("name", "Weekend Groceries")
                .put("list", "shopping")
                .put("ids", JSONArray(listOf(src1, src2))),
        )
        assertEquals("template_save", saved.getString("action"))
        assertEquals(2, saved.getInt("item_count"))
        assertFalse(saved.getBoolean("replaced"))

        val replaced = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "template_save")
                .put("name", "  weekend   groceries ")
                .put("list", "shopping"),
        )
        assertTrue(replaced.getBoolean("replaced"))
        assertEquals(1, replaced.getInt("template_count"))

        countingContext.resetCounts()
        val listed = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "template_list"),
        )
        assertEquals(1, listed.getInt("count"))
        assertEquals(0, countingContext.editCount)
        assertEquals(0, countingContext.commitCount)

        // Plan store must not see personal templates
        assertEquals(
            0,
            PocketLists.execute(
                countingContext,
                plan = true,
                JSONObject().put("action", "template_list"),
            ).getInt("count"),
        )

        val applied = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "template_apply")
                .put("name", "weekend groceries")
                .put("target_list", "todo"),
        )
        assertEquals(2, applied.getInt("created_count"))
        val createdIds = strings(applied.getJSONArray("created_ids")).toSet()
        assertEquals(2, createdIds.size)
        assertFalse(src1 in createdIds)
        assertFalse(src2 in createdIds)
        val createdItems = applied.getJSONArray("items")
        for (i in 0 until createdItems.length()) {
            val row = createdItems.getJSONObject(i)
            assertFalse(row.getBoolean("done"))
            assertEquals("todo", row.getString("list"))
        }
        assertEquals("high", createdItems.getJSONObject(0).getString("priority"))
        assertEquals(listOf("dairy"), strings(createdItems.getJSONObject(0).getJSONArray("tags")))

        // Applying non-expense template to expenses must fail
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "template_apply")
                    .put("name", "weekend groceries")
                    .put("target_list", "expenses"),
            )
        }

        // Expense template drops amount when applied to todo
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "template_save")
                .put("name", "Daily Coffee")
                .put("ids", JSONArray(listOf(expId))),
        )
        val expToTodo = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject()
                .put("action", "template_apply")
                .put("name", "Daily Coffee")
                .put("target_list", "todo"),
        )
        assertFalse(expToTodo.getJSONArray("items").getJSONObject(0).has("amount"))

        // Enforce MAX_TEMPLATES = 20 cap
        for (i in 3..PocketLists.MAX_TEMPLATES) {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "template_save")
                    .put("name", "Template $i")
                    .put("ids", JSONArray(listOf(src2))),
            )
        }
        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject()
                    .put("action", "template_save")
                    .put("name", "Template Overflow")
                    .put("ids", JSONArray(listOf(src2))),
            )
        }

        val removed = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "template_remove").put("name", "Daily Coffee"),
        )
        assertEquals(PocketLists.MAX_TEMPLATES - 1, removed.getInt("template_count"))
        assertThrowsIllegalState {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "template_remove").put("name", "Daily Coffee"),
            )
        }
    }

    @Test
    fun undoRestoresEditsDeletesMergesArchivesWithoutClobberingUnrelatedItemsAndIsBounded() {
        countingContext.resetCounts()
        val emptyUndo = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "undo"),
        )
        assertFalse(emptyUndo.getBoolean("undone"))
        assertEquals(0, countingContext.editCount)

        seed(
            "personal",
            item("a", "todo", "Alpha", 100L, done = false),
            item("b", "todo", "Beta", 200L, done = false),
            item("b-dup", "todo", "  beta ", 300L, done = true),
        )
        // Edit A
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "edit").put("id", "a").put("text", "Alpha v2").put("priority", "high"),
        )
        // Simulate an unrelated newer item inserted externally without an undo record
        val current = JSONArray(prefs.getString("personal", "[]"))
        current.put(item("ext", "notes", "External note", 999L, done = false))
        assertTrue(prefs.edit().putString("personal", current.toString()).commit())

        val undoEdit = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "undo"),
        )
        assertTrue(undoEdit.getBoolean("undone"))
        assertEquals("edit", undoEdit.getString("undone_action"))
        val afterUndoEdit = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list"),
        ).getJSONArray("items")
        assertEquals(listOf("a", "b", "b-dup", "ext"), itemIds(afterUndoEdit))
        assertEquals("Alpha", afterUndoEdit.getJSONObject(0).getString("text"))
        assertEquals("normal", afterUndoEdit.getJSONObject(0).getString("priority"))

        // Remove A and restore via undo at original position without touching ext
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "remove").put("id", "a"),
        )
        val undoRemove = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "undo"),
        )
        assertEquals("remove", undoRemove.getString("undone_action"))
        assertEquals(
            listOf("a", "b", "b-dup", "ext"),
            itemIds(PocketLists.execute(countingContext, false, JSONObject().put("action", "list")).getJSONArray("items")),
        )

        // Merge duplicates then undo restores both earliest done=false and duplicate item
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "merge_duplicates").put("list", "todo"),
        )
        assertEquals(
            listOf("a", "b", "ext"),
            itemIds(PocketLists.execute(countingContext, false, JSONObject().put("action", "list")).getJSONArray("items")),
        )
        val undoMerge = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "undo"),
        )
        assertEquals("merge_duplicates", undoMerge.getString("undone_action"))
        val afterUndoMerge = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "todo"),
        ).getJSONArray("items")
        assertEquals(listOf("a", "b", "b-dup"), itemIds(afterUndoMerge))
        assertFalse(afterUndoMerge.getJSONObject(1).getBoolean("done"))
        assertTrue(afterUndoMerge.getJSONObject(2).getBoolean("done"))

        // Archive completed then undo restores item and removes from archive
        val archiveRes = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "archive_completed").put("list", "todo"),
        )
        assertEquals(1, archiveRes.getInt("archived_count"))
        assertEquals(
            listOf("b-dup"),
            itemIds(PocketLists.execute(countingContext, false, JSONObject().put("action", "list_archived")).getJSONArray("items")),
        )
        assertEquals(
            listOf("a", "b"),
            itemIds(PocketLists.execute(countingContext, false, JSONObject().put("action", "list").put("list", "todo")).getJSONArray("items")),
        )
        val undoArchive = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "undo"),
        )
        assertEquals("archive_completed", undoArchive.getString("undone_action"))
        assertEquals(
            0,
            PocketLists.execute(countingContext, false, JSONObject().put("action", "list_archived")).getInt("count"),
        )
        assertEquals(
            listOf("a", "b", "b-dup"),
            itemIds(PocketLists.execute(countingContext, false, JSONObject().put("action", "list").put("list", "todo")).getJSONArray("items")),
        )

        // Bound check: 12 edits retain only last MAX_UNDO_STEPS (10)
        for (i in 1..(PocketLists.MAX_UNDO_STEPS + 2)) {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "edit").put("id", "a").put("text", "Step $i"),
            )
        }
        var undoneCount = 0
        while (PocketLists.execute(countingContext, false, JSONObject().put("action", "undo")).getBoolean("undone")) {
            undoneCount++
        }
        assertEquals(PocketLists.MAX_UNDO_STEPS, undoneCount)
        assertEquals(
            "Step 2",
            PocketLists.execute(countingContext, false, JSONObject().put("action", "list").put("list", "todo"))
                .getJSONArray("items").getJSONObject(0).getString("text"),
        )
    }

    @Test
    fun undoRestoreFailsWithoutPoppingWhenActiveStoreIsFull() {
        val entries = (1..100).map { idx -> item("id-$idx", "todo", "Item $idx", idx.toLong(), done = false) }
        seed("personal", *entries.toTypedArray())
        PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "remove").put("id", "id-1"),
        )
        // Fill slot back up directly without touching undo stack
        val filled = JSONArray(prefs.getString("personal", "[]"))
        filled.put(item("replacement", "todo", "New", 999L, done = false))
        assertTrue(prefs.edit().putString("personal", filled.toString()).commit())

        assertThrowsIllegalState {
            PocketLists.execute(countingContext, false, JSONObject().put("action", "undo"))
        }
        // Undo entry must remain intact after freeing the replacement slot
        val freed = JSONArray()
        val stored = JSONArray(prefs.getString("personal", "[]"))
        for (i in 0 until stored.length()) {
            val row = stored.getJSONObject(i)
            if (row.getString("id") != "replacement") freed.put(row)
        }
        assertTrue(prefs.edit().putString("personal", freed.toString()).commit())
        assertTrue(PocketLists.execute(countingContext, false, JSONObject().put("action", "undo")).getBoolean("undone"))
        val restored = PocketLists.execute(countingContext, false, JSONObject().put("action", "list"))
        assertEquals(100, restored.getInt("count"))
        assertEquals("id-1", restored.getJSONArray("items").getJSONObject(0).getString("id"))
    }

    @Test
    fun archiveCompletedPreservesExpenseRollupBoundsRingAndSupportsUndoEviction() {
        seed(
            "personal",
            item("e1", "expenses", "Coffee", 100L, done = true, amount = "12.50"),
            item("e2", "expenses", "Coffee", 200L, done = false, amount = "7.50"),
            item("t1", "todo", "Done task", 300L, done = true),
            item("t2", "todo", "Open task", 400L, done = false),
        )
        val archivedExpenses = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "archive_completed").put("list", "expenses"),
        )
        assertEquals(1, archivedExpenses.getInt("archived_count"))
        assertEquals(0, archivedExpenses.getInt("evicted_count"))
        assertEquals(1, archivedExpenses.getInt("remaining_count"))
        assertEquals("12.50", archivedExpenses.getString("archived_expense_total"))

        val activeList = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "expenses"),
        )
        assertEquals("7.50", activeList.getString("total"))
        assertEquals("7.50", activeList.getString("active_total"))
        assertEquals("12.50", activeList.getString("archived_total"))

        val combinedList = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list").put("list", "expenses").put("include_archived", true),
        )
        assertEquals("20.00", combinedList.getString("total"))
        assertEquals("7.50", combinedList.getString("active_total"))
        assertEquals("12.50", combinedList.getString("archived_total"))

        val spendingActiveOnly = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "spending"),
        )
        assertEquals("7.50", spendingActiveOnly.getString("total"))
        assertEquals("12.50", spendingActiveOnly.getString("archived_total"))

        val spendingAll = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "spending").put("include_archived", true),
        )
        assertEquals("20.00", spendingAll.getString("total"))
        assertEquals(2, spendingAll.getJSONArray("groups").getJSONObject(0).getInt("count"))

        countingContext.resetCounts()
        val listedArchive = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "list_archived").put("list", "expenses"),
        )
        assertEquals(1, listedArchive.getInt("count"))
        assertEquals("12.50", listedArchive.getString("total"))
        assertEquals(listOf("e1"), itemIds(listedArchive.getJSONArray("items")))
        assertEquals(0, countingContext.editCount)

        // Pre-seed 99 archived items, archive 3 more -> 2 evicted, undo restores the 2 evicted items
        val existingArchived = JSONArray()
        for (i in 1..99) {
            existingArchived.put(item("arch-$i", "todo", "Archived $i", i.toLong(), done = true))
        }
        assertTrue(prefs.edit().putString("personal_archived", existingArchived.toString()).commit())
        seed(
            "personal",
            item("d1", "todo", "Done 1", 10L, done = true),
            item("d2", "todo", "Done 2", 20L, done = true),
            item("d3", "todo", "Done 3", 30L, done = true),
        )
        val overflowArchive = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "archive_completed").put("list", "todo"),
        )
        assertEquals(3, overflowArchive.getInt("archived_count"))
        assertEquals(2, overflowArchive.getInt("evicted_count"))
        assertEquals(PocketLists.MAX_ARCHIVED, overflowArchive.getInt("archive_total_count"))

        val undoneOverflow = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "undo"),
        )
        assertTrue(undoneOverflow.getBoolean("undone"))
        assertEquals(99, PocketLists.execute(countingContext, false, JSONObject().put("action", "list_archived")).getInt("total_count"))
        assertEquals(
            listOf("d1", "d2", "d3"),
            itemIds(PocketLists.execute(countingContext, false, JSONObject().put("action", "list")).getJSONArray("items")),
        )
    }

    @Test
    fun exportNeutralizesCsvFormulaInjectionQuotesRfc4180EscapesMarkdownAndBoundsSize() {
        seed(
            "personal",
            item("f1", "todo", "=SUM(A1,B1)", 100L, done = false).put("tags", JSONArray(listOf("sec"))),
            item("f2", "todo", "+cmd|'/C calc'!A0", 200L, done = false),
            item("f3", "todo", "-1+1", 300L, done = false),
            item("f4", "todo", "@SUM(1+1)", 400L, done = false),
            item("f5", "todo", "\t=1+1", 500L, done = false),
            item("f6", "todo", "\r=1+1", 600L, done = false),
            item("f7", "todo", "He said \"hi\", ok | <tag>\nline2", 700L, done = true),
            item("f8", "expenses", "Tea", 800L, done = false, amount = "4.20"),
        )
        countingContext.resetCounts()
        val csvResult = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "export").put("format", "csv"),
        )
        assertEquals("csv", csvResult.getString("format"))
        assertEquals("text/csv; charset=utf-8", csvResult.getString("mime_type"))
        assertEquals(8, csvResult.getInt("row_count"))
        assertEquals(8, csvResult.getInt("total_count"))
        assertEquals("4.20", csvResult.getString("expense_total"))
        assertFalse(csvResult.getBoolean("truncated"))
        assertEquals(0, countingContext.editCount)

        val csv = csvResult.getString("content")
        assertTrue(csv.startsWith("id,list,text,done,priority,tags,due_date,amount,created_ms\n"))
        assertTrue(csv.contains("\"'=SUM(A1,B1)\""))
        assertTrue(csv.contains("'+cmd|'/C calc'!A0"))
        assertTrue(csv.contains("'-1+1"))
        assertTrue(csv.contains("'@SUM(1+1)"))
        assertTrue(csv.contains("'\t=1+1"))
        assertTrue(csv.contains("\"'\r=1+1\""))
        assertTrue(csv.contains("\"He said \"\"hi\"\", ok | <tag>\nline2\""))

        val mdResult = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "export").put("format", "markdown"),
        )
        assertEquals("markdown", mdResult.getString("format"))
        assertEquals("text/markdown; charset=utf-8", mdResult.getString("mime_type"))
        val md = mdResult.getString("content")
        assertTrue(md.startsWith("| List | Text | Done | Priority | Tags | Due Date | Amount |\n| --- | --- | --- | --- | --- | --- | --- |\n"))
        assertTrue(md.contains("ok \\| &lt;tag&gt; line2"))
        assertTrue(md.contains("Total: 8 | Open: 7 | Done: 1 | Expenses: 4.20"))

        assertThrowsIllegalArgument {
            PocketLists.execute(
                countingContext,
                plan = false,
                JSONObject().put("action", "export").put("format", "xml"),
            )
        }

        // Bounded output size check for both CSV and Markdown
        val largeEntries = (1..100).map { idx ->
            item("big-$idx", "todo", "测".repeat(200), idx.toLong(), done = false)
        }
        seed("personal", *largeEntries.toTypedArray())
        val boundedCsv = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "export").put("format", "csv"),
        )
        assertTrue(boundedCsv.getBoolean("truncated"))
        assertTrue(boundedCsv.getInt("row_count") < 100)
        assertTrue(boundedCsv.getInt("byte_length") <= PocketLists.MAX_EXPORT_BYTES)
        assertTrue(boundedCsv.getString("content").toByteArray(Charsets.UTF_8).size <= PocketLists.MAX_EXPORT_BYTES)

        val boundedMd = PocketLists.execute(
            countingContext,
            plan = false,
            JSONObject().put("action", "export").put("format", "markdown"),
        )
        assertTrue(boundedMd.getBoolean("truncated"))
        assertTrue(boundedMd.getInt("row_count") < 100)
        assertTrue(boundedMd.getInt("byte_length") <= PocketLists.MAX_EXPORT_BYTES)
        assertTrue(boundedMd.getString("content").contains("Total: 100 | Open: 100 | Done: 0 | Expenses: 0.00"))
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
