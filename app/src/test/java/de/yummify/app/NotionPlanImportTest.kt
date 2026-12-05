package de.yummify.app

import com.google.gson.Gson
import de.yummify.app.data.model.MealPlanItem
import de.yummify.app.data.model.MealType
import de.yummify.app.data.model.NotionPlan
import de.yummify.app.data.model.Recipe
import de.yummify.app.data.remote.NotionRecipeReader
import de.yummify.app.data.repository.MealPlanRepository
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class NotionPlanImportTest {
    private val today = LocalDate.of(2026, 12, 5)
    private val recipes = listOf("a", "b", "c", "d", "e").map { Recipe(it, "Rezept $it", "", "", null, null, null, null, null, "all", emptyList(), ingredients = emptyList(), instructions = emptyList()) }
    private fun meal(recipe: String, date: String, type: MealType = MealType.LUNCH, cooked: Boolean = false) =
        MealPlanItem("m-$recipe-$date-$type", "Sa", 1, type, recipe, "Rezept $recipe", "", null, null, null, cooked, date)
    private fun plan(date: String?, type: MealType? = null) = NotionPlan(date?.let { LocalDate.parse(it) }, type)
    private fun import(meals: List<MealPlanItem>, synced: Map<String, String>, notion: Map<String, NotionPlan>) =
        MealPlanRepository.importNotionPlans(meals, synced, notion, recipes, today) { "neu" }

    @Test fun dateSetInNotionIsPlannedAsLunch() {
        val result = import(emptyList(), emptyMap(), mapOf("a" to plan("2026-12-07")))
        val meal = result.meals.single()
        assertEquals("a", meal.recipeId)
        assertEquals("2026-12-07", meal.plannedDate)
        assertEquals(MealType.LUNCH, meal.mealType)
        assertEquals("Mo", meal.dayOfWeek)
        assertEquals(mapOf("a" to "2026-12-07"), result.synced)
        assertEquals(1, result.imported)
        // Nothing is left to write back: the plan now matches Notion.
        assertTrue(MealPlanRepository.pendingPlannedUpdates(result.meals, result.synced, today).isEmpty())
    }

    @Test fun mealColumnFromNotionIsUsed() {
        assertEquals(MealType.DINNER, import(emptyList(), emptyMap(), mapOf("a" to plan("2026-12-07", MealType.DINNER))).meals.single().mealType)
    }

    @Test fun takenLunchFallsBackToTheNextFreeSlot() {
        val lunch = meal("b", "2026-12-07")
        val result = import(listOf(lunch), mapOf("b" to "2026-12-07"), mapOf("a" to plan("2026-12-07")))
        assertEquals(MealType.DINNER, result.meals.single { it.recipeId == "a" }.mealType)
        assertTrue(lunch in result.meals)
    }

    @Test fun fullDayPlansNothingAndKeepsNotionUntouched() {
        val day = MealType.values().mapIndexed { i, type -> meal(listOf("b", "c", "d", "e")[i], "2026-12-07", type) }
        val synced = day.associate { it.recipeId!! to "2026-12-07" }
        val result = import(day, synced, mapOf("a" to plan("2026-12-07")))
        assertEquals(day, result.meals)
        assertNull(result.synced["a"])
        assertTrue(MealPlanRepository.pendingPlannedUpdates(result.meals, result.synced, today).isEmpty())
    }

    @Test fun movedDateInNotionMovesTheUpcomingEntry() {
        val result = import(listOf(meal("a", "2026-12-07", MealType.DINNER)), mapOf("a" to "2026-12-07"), mapOf("a" to plan("2026-12-09")))
        assertEquals(listOf("2026-12-09"), result.meals.map { it.plannedDate })
        assertEquals(mapOf("a" to "2026-12-09"), result.synced)
    }

    @Test fun clearedDateInNotionRemovesTheUpcomingEntry() {
        val result = import(listOf(meal("a", "2026-12-07")), mapOf("a" to "2026-12-07"), mapOf("a" to plan(null)))
        assertTrue(result.meals.isEmpty())
        assertTrue(result.synced.isEmpty())
    }

    @Test fun cookedAndPastEntriesStayAsHistory() {
        val past = meal("a", "2026-12-01", cooked = true)
        val result = import(listOf(past), mapOf("a" to "2026-12-01"), mapOf("a" to plan(null)))
        assertEquals(listOf(past), result.meals)
        // Not written back to Notion either.
        assertTrue(MealPlanRepository.pendingPlannedUpdates(result.meals, result.synced, today).isEmpty())
    }

    @Test fun pendingChangeInTheAppWins() {
        // Planned in the app for the 8th, not yet written; Notion meanwhile says the 10th.
        val meals = listOf(meal("a", "2026-12-08"))
        val result = import(meals, mapOf("a" to "2026-12-07"), mapOf("a" to plan("2026-12-10")))
        assertEquals(meals, result.meals)
        assertEquals(mapOf("a" to LocalDate.of(2026, 12, 8)), MealPlanRepository.pendingPlannedUpdates(result.meals, result.synced, today))
    }

    @Test fun unchangedNotionChangesNothing() {
        val meals = listOf(meal("a", "2026-12-07"))
        val result = import(meals, mapOf("a" to "2026-12-07"), mapOf("a" to plan("2026-12-07")))
        assertEquals(meals, result.meals)
        assertEquals(0, result.imported)
    }

    @Test fun pastDatesInNotionAreNotPlanned() {
        val result = import(emptyList(), emptyMap(), mapOf("a" to plan("2026-11-20")))
        assertTrue(result.meals.isEmpty())
        assertTrue(MealPlanRepository.pendingPlannedUpdates(result.meals, result.synced, today).isEmpty())
    }

    @Test fun unknownRecipeIsSkipped() {
        assertTrue(import(emptyList(), emptyMap(), mapOf("x" to plan("2026-12-07"))).meals.isEmpty())
    }

    @Test fun readerTakesDateAndMealFromThePage() {
        val gson = Gson()
        val page = gson.toJsonTree(mapOf("id" to "p1", "properties" to mapOf(
            "Name" to mapOf("type" to "title", "title" to listOf(mapOf("plain_text" to "Pasta"))),
            "Geplant am" to mapOf("type" to "date", "date" to mapOf("start" to "2026-12-07T18:00:00.000+01:00")),
            "Mahlzeit" to mapOf("type" to "select", "select" to mapOf("name" to "Abendessen"))
        ))).asJsonObject
        assertEquals(NotionPlan(LocalDate.of(2026, 12, 7), MealType.DINNER), NotionRecipeReader.plan(page))
    }

    @Test fun readerReportsEmptyDateAndMissingColumn() {
        val gson = Gson()
        val empty = gson.toJsonTree(mapOf("id" to "p1", "properties" to mapOf("Geplant am" to mapOf("type" to "date", "date" to null)))).asJsonObject
        assertEquals(NotionPlan(null, null), NotionRecipeReader.plan(empty))
        val none = gson.toJsonTree(mapOf("id" to "p1", "properties" to mapOf("Name" to mapOf("type" to "title", "title" to emptyList<Any>())))).asJsonObject
        assertNull(NotionRecipeReader.plan(none))
    }
}
