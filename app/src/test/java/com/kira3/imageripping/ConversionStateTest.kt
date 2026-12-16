package com.kira3.imageripping

import com.kira3.imageripping.rip.ChdResult
import com.kira3.imageripping.rip.ConflictStage
import com.kira3.imageripping.rip.OverwriteChoice
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConversionStateTest {
    @Test fun questionAndCompletionRemainAvailableToNewObservers() = runBlocking {
        assertTrue(Tasks.begin(Tasks.Kind.CONVERT))
        try {
            assertFalse(Tasks.begin(Tasks.Kind.RIP))
            val decision = async(start = CoroutineStart.UNDISPATCHED) {
                Tasks.askOverwrite(listOf("game.chd"), ConflictStage.BEFORE_RIP)
            }
            val question = requireNotNull(Tasks.state.value.question)
            Tasks.answer(question, OverwriteChoice.RENAME)
            assertEquals(OverwriteChoice.RENAME, decision.await())
            assertNull(Tasks.state.value.question)
            val result = ChdResult("game (2).chd", 1024, 2048, emptyList())
            Tasks.end(conversion = result)
            assertSame(result, Tasks.state.value.conversion)
            assertFalse(Tasks.isRunning)
            Tasks.dismissConversion()
            assertNull(Tasks.state.value.conversion)
        } finally {
            Tasks.end()
        }
    }
}
