package ru.titeha.shiftalarm.ui

import kotlinx.coroutines.CancellationException

/** A failed commit may already change prefs memory: do not claim rollback or reschedule success. */
internal suspend fun updateWorkWeek(
    title: String,
    save: suspend () -> Boolean,
    reschedule: suspend () -> Int,
    onError: (Exception) -> Unit,
): String {
    val saved = try { save() } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        onError(error)
        false
    }
    if (!saved) return WORK_WEEK_NOT_SAVED
    val failures = try { reschedule() } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        onError(error)
        null
    }
    return workWeekMessage(title, failures)
}
