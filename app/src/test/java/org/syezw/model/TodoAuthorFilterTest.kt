package org.syezw.model

import org.junit.Assert.assertEquals
import org.junit.Test
import org.syezw.data.TodoTask

class TodoAuthorFilterTest {
    private val a = TodoTask(name = "Buy milk", author = "甲", createdAt = 1, completedAt = null)
    private val b = a.copy(author = "乙")
    private val tasks = listOf(a, b, b.copy(name = "Read"))
    private val state = TodoUiState().withTasks(tasks, "甲")

    @Test
    fun defaultsToCurrentAuthorAndTracksSettings() {
        assertEquals(listOf(a), state.tasks)
        assertEquals(tasks.drop(1), state.withTasks(tasks, "乙").tasks)
        assertEquals(emptyList<TodoTask>(), state.withTasks(tasks, "丙").tasks)
    }

    @Test
    fun searchCombinesWithAuthorAndSurvivesRefresh() {
        val filtered = state.copy(selectedAuthor = "乙", searchQuery = "MILK")
        assertEquals(listOf(b), filtered.withTasks(tasks, "甲").tasks)
        assertEquals(listOf(a, b), filtered.copy(selectedAuthor = null).tasks)
        assertEquals(tasks.drop(1), filtered.copy(searchQuery = "").tasks)
    }
}
