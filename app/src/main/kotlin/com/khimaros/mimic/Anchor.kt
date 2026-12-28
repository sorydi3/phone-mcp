package com.khimaros.mimic

import java.io.File

// which content of access.json counts, kept in a file of its own and in another directory. the
// encryption cannot tell an old copy of access.json from the last one: both are the app's own. so a
// copy from before a revocation would bring the client back, and one from before there was any
// encryption would be taken over again. this has the sha-256 of what may be there, and Storage
// refuses anything else.
//
// the two files cannot be replaced in one step, so for a moment two contents count:
//   expect  before the new content gets its name: it counts, and so does what is there now.
//   pin     once the new content is there for good: only that counts. a change is reported as saved
//           only after this.
// if the new content does not get its name after all, expect puts back what counted before.
// so whenever the app dies, what is in access.json counts, and nothing older than the last change
// that was reported as saved does (see Storage.write).
//
// it is not encrypted, and has nothing secret in it. whoever can replace both files can go back:
// that takes the app's private data, and this does not protect from it.
//
// only Storage uses it, with `saving` held, and off the main thread. each step throws if it fails.
open class Anchor(dir: File) {
    // the app's data directory itself is there from the start, and syncing it makes this file's name
    // survive a power loss. a directory made for it could be lost with the file in it.
    private val file = StateFile(dir, NAME)

    // null only if there is none: nothing was saved yet by a version of the app that has this. it may
    // be empty, and then nothing counts: starting over from a file that was refused has failed. what
    // this returns may not survive a power loss before sync.
    fun read(): List<String>? {
        val lines = String(file.read() ?: return null, Charsets.UTF_8).split("\n")
        check(lines.size >= 2 &&lines.first() == HEADER && lines.last().isEmpty()) { "the anchor is damaged" }
        val prints = lines.subList(1, lines.size - 1)
        check(prints.all { it == NONE || PRINT.matches(it) }) { "the anchor is damaged" }
        return prints
    }

    open fun expect(prints: List<String>) = write(prints)

    open fun pin(print: String) = write(listOf(print))

    // what read returns survives a power loss after this. if it fails in write, the new anchor is
    // there, but the one before it may come back. a restart cannot tell, so it does this again.
    open fun sync() = file.sync()

    // returns only once it would survive a power loss. if it throws, either may be there.
    private fun write(prints: List<String>) {
        file.prepare((listOf(HEADER) + prints).joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        file.land()
        sync()
    }

    companion object {
        const val NAME = "access.anchor"

        // stands for there being no access.json.
        const val NONE = "none"

        private const val HEADER = "access anchor 1"
        private val PRINT = Regex("[0-9a-f]{64}")
    }
}
