package com.khimaros.mimic

import android.content.Context
import android.content.ContextWrapper
import java.io.IOException

// the steps of replacing the file (see StateFile), and of deleting files in the old format
// when the user starts over (see Storage).
enum class Step { PREPARE, LAND, SYNC, CLEAR }

// debug builds only: a context through which some steps of saving fail, as if the disk had
// filled up or broken. fails picks them, by the step and the number of the attempt at it,
// from 1. a step that fails does nothing; all else is real. the app takes a context for
// each change, so it needs no switch of its own for this.
//
// before runs right before each step. for LAND that is with Access's lock held, after the
// check that the new file is still wanted. then runs after each step, before the app hears
// how it went, and never with the lock held: after LAND it runs once the lock is let go,
// just before SYNC, and so not at all if LAND fails.
class FaultyStorage(
    base: Context,
    private val fails: (Step, Int) -> Boolean,
    private val before: (Step) -> Unit = {},
    private val then: (Step) -> Unit = {},
) : ContextWrapper(base), StateFile.Source {

    private val attempts = HashMap<Step, Int>()
    private var landed = false

    // how often the user was told that a change might not survive a power loss.
    @Volatile var warnings = 0
        private set

    override fun toldUnsynced() {
        warnings++
    }

    override fun getApplicationContext(): Context = this

    override val stateFile: StateFile = object : StateFile(base.filesDir) {
        override fun prepare(content: ByteArray) = thenAfter(Step.PREPARE) { super.prepare(content) }
        override fun land() {
            attempt(Step.LAND) { super.land() }
            landed = true
        }
        override fun sync() {
            if (landed) {
                landed = false
                then(Step.LAND)
            }
            thenAfter(Step.SYNC) { super.sync() }
        }
    }

    override fun deleteSharedPreferences(name: String): Boolean =
        thenAfter(Step.CLEAR) { super.deleteSharedPreferences(name) }

    private fun <T> thenAfter(step: Step, real: () -> T): T =
        try { attempt(step, real) } finally { then(step) }

    private fun <T> attempt(step: Step, real: () -> T): T {
        val number = (attempts[step] ?: 0) + 1
        attempts[step] = number
        before(step)
        if (fails(step, number)) throw IOException("$step was made to fail")
        return real()
    }
}
