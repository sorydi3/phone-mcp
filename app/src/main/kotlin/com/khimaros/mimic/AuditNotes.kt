package com.khimaros.mimic

import android.system.Os
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

// what the log lacks, counted from the very first entry on: these numbers only go up, also when
// the log is cleared (but see AuditChain.cutBack).
data class Losses(
    // entries that could not be written: commands that did not run because of that, and
    // anything else, which happened all the same.
    val commands: Long = 0,
    val events: Long = 0,

    // how often it was not known whether an entry was written: so some of those that were counted
    // may be in the log after all, or some may not be counted.
    val uncertain: Long = 0,

    // bytes of unfinished entries that were cut off.
    val cut: Long = 0,
) {
    operator fun minus(o: Losses) = Losses(commands - o.commands, events - o.events, uncertain - o.uncertain, cut - o.cut)

    // the higher one of each number.
    fun atLeast(o: Losses) = Losses(
        maxOf(commands, o.commands), maxOf(events, o.events), maxOf(uncertain, o.uncertain), maxOf(cut, o.cut),
    )

    fun encode() = JSONArray(listOf(commands, events, uncertain, cut))

    companion object {
        fun decode(arr: JSONArray) = Losses(arr.getLong(0), arr.getLong(1), arr.getLong(2), arr.getLong(3))
    }
}

// what the audit log has to know after a restart, but cannot say in an entry yet.
data class AuditNotes(
    // what is wrong with the log, and the number of the chain that this is about. it stays until
    // the log is cleared, whatever the files look like later: a log that was cut short, and then
    // looks whole, is still damaged.
    val damage: String? = null,
    val chain: Int = 0,

    // all losses, and those of them that the log tells of. the log itself says the latter too,
    // and is right if it says more: see AuditChain.reconcile.
    val all: Losses = Losses(),
    val told: Losses = Losses(),

    // when the first entry was lost that the log does not tell of.
    val since: Long = 0,

    // the ids of changes that are in `all`, and that a journal may still have. the next start finds
    // such a change missing again, and must not count it again (see AuditChain.missedChange).
    val counted: List<String> = emptyList(),

    // some that were counted did not fit in there. so one that is found in a journal, and is not in
    // `counted`, may have been counted or not.
    val crowded: Boolean = false,
) {
    val untold: Losses get() = all - told
}

// the file with the notes. it has its full size from the start and is overwritten in place,
// so that it needs no new space from a disk that is full, which is when it matters most (a
// file system that never overwrites, such as f2fs, may still refuse). there are two slots,
// written in turn, each with its own hash: a write that is cut short leaves the other one.
class AuditNotesFile(dir: File) {
    private val file = File(dir, NAME)
    private val next = File(dir, "$NAME.new")

    // goes up with every write. its parity picks the slot.
    private var turn = 0L

    // throws if the file cannot be read, or if neither slot is good, which no crash can cause.
    fun read(): AuditNotes {
        if (StateFile.absent(file)) return AuditNotes()
        val bytes = file.readBytes()
        val (number, notes) = (0 until SLOTS).mapNotNull { parse(bytes, it) }.maxByOrNull { it.first }
            ?: throw AuditChain.Damaged("the notes about the log are damaged")
        turn = number
        return notes
    }

    // returns once it is on disk. the turn goes up only then: what failed may have damaged its
    // slot, so the next try is for the same one.
    fun write(notes: AuditNotes) {
        if (StateFile.absent(file)) return make(notes)
        val number = turn + 1
        RandomAccessFile(file, "rw").use {
            it.seek(number % SLOTS * SLOT_BYTES)
            it.write(slot(number, notes))
            it.fd.sync()
        }
        turn = number
    }

    // take up the space, before it is needed.
    fun reserve() {
        if (StateFile.absent(file)) make(AuditNotes())
    }

    private fun make(notes: AuditNotes) {
        FileOutputStream(next).use {
            for (i in 0 until SLOTS) it.write(slot(i.toLong(), notes))
            it.fd.sync()
        }
        Os.rename(next.path, file.path)
        turn = SLOTS - 1L
    }

    private fun slot(number: Long, notes: AuditNotes): ByteArray {
        val json = JSONObject().put("turn", number).put("damage", notes.damage ?: "").put("chain", notes.chain)
            .put("all", notes.all.encode()).put("told", notes.told.encode()).put("since", notes.since)
            .put("counted", notes.counted.joinToString(" ")).put("crowded", notes.crowded).toString()
        val bytes = "${hash(json)} $json".toByteArray(Charsets.UTF_8)
        if (bytes.size > SLOT_BYTES) throw IOException("the note is too long")
        return bytes.copyOf(SLOT_BYTES)  // the rest is zeros
    }

    private fun parse(bytes: ByteArray, index: Int): Pair<Long, AuditNotes>? {
        if (bytes.size < (index + 1) * SLOT_BYTES) return null
        val text = String(bytes, index * SLOT_BYTES, SLOT_BYTES, Charsets.UTF_8).trimEnd('\u0000')
        val json = text.substringAfter(' ', "")
        if (text.substringBefore(' ') != hash(json)) return null
        return try {
            val o = JSONObject(json)
            o.getLong("turn") to AuditNotes(
                o.getString("damage").ifEmpty { null }, o.getInt("chain"),
                Losses.decode(o.getJSONArray("all")), Losses.decode(o.getJSONArray("told")), o.getLong("since"),
                o.getString("counted").split(' ').filter { it.isNotEmpty() }, o.getBoolean("crowded"),
            )
        } catch (_: JSONException) {
            null
        }
    }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    companion object {
        const val NAME = "notes"  // not the name of a segment
        private const val SLOTS = 2

        // enough for AuditChain.MAX_COUNTED ids of 16 characters, and 1 KiB of the rest.
        private const val SLOT_BYTES = 4096
    }
}
