package com.khimaros.mimic

import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

// the files of the audit log, and the hash chain through them. not thread-safe: AuditLog
// uses it on one thread. everything here waits for the disk.
//
// an entry is a line: a hash, a space, and json that begins with the entry's number. the
// hash is the sha-256 of the hash before it, a line break, and the json. so an entry cannot
// be changed, left out, or moved without every hash after it changing too. it is not a
// secret, so whoever can write these files could make up a whole new chain: comparing the
// latest hash with one noted or exported earlier shows that. so does it if the newest
// entries were cut off while the app was not running, which the chain alone cannot tell.
// while it runs, it knows where the chain ended, and notices.
//
// the log is split into segments, files named by the number of the chain (it goes up when the
// log is cleared) and of the segment. the first entry of each says which hash it goes on
// from, which segment is the oldest that is kept, and the place in the chain just before that
// one. so the oldest can be deleted to make room, and the rest still be checked: what was
// dropped on purpose is on record, and anything else that is gone shows.
//
// some of what is dropped may still be needed: which changes the log has had (see
// AuditLog.kept). the first entry of a new segment names those, so they are on disk again
// before the segments that said so are deleted.
//
// what has to outlast a restart, but is not in an entry yet, is in the notes (AuditNotesFile):
// damage that was found, entries that were lost, and unfinished ones that were cut off. it is
// noted before it is acted on. losses are counted up and never reset. an entry about them has, in
// `told`, the counts up to which the log has told of them, and so has the first entry of each
// segment. so it is the entry itself that settles them, in the same write, and not a change to the
// notes after it: if the app dies in between, or the notes cannot be written, the next start
// reads in the log what it has told already, and tells of nothing twice (see reconcile).
class AuditChain(
    private val dir: File,
    private val segmentBytes: Long = SEGMENT_BYTES,
    private val maxSegments: Int = MAX_SEGMENTS,

    // only the device tests bring their own: one that fails.
    private val delete: (File) -> Boolean = { it.delete() },

    // asked before a new segment is begun: the texts that its first entry has to have, for found.
    // null if that is not known yet: then nothing is dropped. if it throws, nothing is written.
    private val keep: () -> List<String>? = { emptyList() },
) {
    // the files do not hold what was written to them.
    class Damaged(message: String) : IOException(message)

    class Entry(val kind: String, val at: Long, val fields: List<Pair<String, Any>>)

    // lines: the newest ones, oldest first, as they are in the files. dropped: how many
    // entries were deleted to make room, so the number of the last of them. last, hash: of the
    // newest entry. problem: what is wrong, or null if all of it was checked and is whole;
    // the numbers mean nothing if there is one. undeleted: files that are no longer part of the
    // log, and that could not be deleted. bounded: such files are left out for sure. false if the
    // log is so damaged that it is not known which those are: then some may be in it.
    class View(
        val lines: List<String>, val dropped: Long, val last: Long, val hash: String, val problem: String?,
        val undeleted: Int, val bounded: Boolean,
    )

    // the end of the chain, or a point in it: the number and the hash of an entry.
    private data class Place(val n: Long, val hash: String)

    private class Segment(val chain: Int, val number: Int, val file: File)

    // what the first entry of a segment says. start: the place before it.
    private class Head(val start: Place, val oldest: Int, val after: Place)

    // which segments are part of the log: those of this chain, from the oldest on. exact: that is
    // so, and not only the best guess.
    private class Bounds(val chain: Int, val oldest: Int, val exact: Boolean)

    // the rest is as of the last write. if not opened, the files are looked at again first, and
    // have to go up to the same end (NOWHERE if that is not known yet).
    private var opened = false
    private var chain = 0
    private var segment = 0
    private var size = 0L
    private var end = NOWHERE
    private var oldest = 1
    private var after = NOWHERE

    // some of an entry that failed may still be behind `size`, since it could not be cut off.
    private var undo = false

    // the last of the notes' `uncertain` is only because of that.
    private var doubted = false

    // old segments that could not be deleted, and how many of them are on record.
    private var undeleted = 0
    private var reported = 0

    // whether all of the log has been checked since the app started.
    private var checked = false

    // null until read. what could not be saved is at least here.
    private var noted: AuditNotes? = null
    private val notesFile = AuditNotesFile(dir)

    // add entries, and return once they are on disk: written, and synced. if this throws, they
    // are not in the log, or might not survive a power loss. nothing is added to a log that is
    // known to be damaged, until it is cleared.
    fun append(entries: List<Entry>) {
        try {
            open()
            if (!checked) view(0)
            notes().damage?.let { throw Damaged(it) }
            // before a new segment takes its place: after that, only view would look at this one.
            requireLength()
            if (size >= segmentBytes) rotate()
            requireRoom()
            val overdue = overdue()
            val lines = StringBuilder()
            var at = end
            for (entry in overdue + entries) {
                val json = encode(at.n + 1, entry)
                at = next(at, json)
                lines.append(at.hash).append(' ').append(json).append('\n')
            }
            val bytes = lines.toString().toByteArray(Charsets.UTF_8)
            // opening it would make a new one if it is gone.
            requireLength()
            try {
                FileOutputStream(fileOf(chain, segment), true).use {
                    it.write(bytes)
                    it.fd.sync()
                }
            } catch (e: IOException) {
                // some, or even all, of it may be there, but it does not count.
                undo = true
                try {
                    cutBack()
                } catch (_: Exception) {
                    // if the app ends before it is cut off, the next start takes it for written.
                    if (!doubted) {
                        doubted = true
                        val n = notes()
                        note(n.copy(all = n.all.copy(uncertain = n.all.uncertain + 1)))
                    }
                }
                throw e
            }
            end = at
            size += bytes.size
            reported = undeleted
            // the entries above have settled this already, whether it can be noted or not.
            val n = notes()
            if (n.told != n.all) note(n.copy(told = n.all))
        } catch (e: Damaged) {
            latch(e)
            opened = false
            throw e
        } catch (e: Exception) {
            opened = false  // look at the files again the next time
            throw e
        }
    }

    // the segment that is written to has to be as long as this process left it.
    private fun requireLength() {
        val file = fileOf(chain, segment)
        if (file.length() != size) throw Damaged("${file.name} was changed by something else")
    }

    // with too many old files that cannot be deleted, nothing more is written, whether there is
    // space left in the newest segment or not. they are tried again each time.
    private fun requireRoom() {
        if (undeleted < MAX_UNDELETED) return
        undeleted = sweep(segments(), chain, oldest)
        if (undeleted >= MAX_UNDELETED) throw IOException("old segments cannot be deleted")
    }

    // an entry could not be written. the next one that is written says so.
    // admission: a command that did not run because of that.
    fun missed(admission: Boolean, at: Long) {
        val n = try { notes() } catch (_: Exception) { return }  // nothing can be noted either then
        val all = if (admission) n.all.copy(commands = n.all.commands + 1) else n.all.copy(events = n.all.events + 1)
        note(n.copy(all = all, since = sinceWith(n, at)))
    }

    // the same for a change that a journal may have, so that each start may find it missing again:
    // it is counted once for all of them. its id is noted in the same write as the count, so a crash
    // leaves both or neither. fresh: it was made just now, so it cannot have been counted before.
    // live: the ids of all changes that a journal may have and the log has not, or null if that is
    // not known. the other ids are not needed any more, and make room.
    //
    // there is room for MAX_COUNTED. past that a fresh one is still counted, but the next start
    // cannot tell. so it counts none that it does not know, and `uncertain` says, once, that some
    // may not be counted.
    fun missedChange(id: String, at: Long, fresh: Boolean, live: () -> Set<String>?) {
        val n = try { notes() } catch (_: Exception) { return }
        if (id in n.counted) return
        val open = live()
        val counted = if (open == null) n.counted else n.counted.filter { it in open }
        // over once all that a journal may have is known by its id.
        val crowded = n.crowded && (open == null || open.any { it !in counted && !(fresh && it == id) })
        if (crowded && !fresh) return
        val room = counted.size < MAX_COUNTED
        val doubt = if (room || crowded) 0 else 1
        note(n.copy(
            all = n.all.copy(events = n.all.events + 1, uncertain = n.all.uncertain + doubt), since = sinceWith(n, at),
            counted = if (room) counted + id else counted, crowded = crowded || !room,
        ))
    }

    // when the first loss was that is not told of yet, once there is one more, at `at`.
    private fun sinceWith(n: AuditNotes, at: Long): Long =
        if (n.untold.commands + n.untold.events == 0L) at else n.since

    // what the log has to say about itself, before anything else. each entry settles only what it
    // is about, since a crash may leave the first of them without the second.
    private fun overdue(): List<Entry> {
        val n = notes()
        val new = n.untold
        val now = System.currentTimeMillis()
        return buildList {
            if (new.cut > 0) add(Entry(REPAIRED, now, listOf(
                "cut_bytes" to new.cut, TOLD to n.told.copy(cut = n.all.cut).encode(),
            )))
            if (new.commands > 0 || new.events > 0 || new.uncertain > 0) add(Entry(GAP, now, listOf(
                "lost" to new.commands + new.events, "commands_not_run" to new.commands, "events" to new.events,
                "since" to n.since, "uncertain" to (new.uncertain > 0), TOLD to n.all.encode(),
            )))
            if (undeleted > 0 && undeleted != reported) add(Entry(UNDELETED, now, listOf("files" to undeleted)))
        }
    }

    // go by the log for what it has told of: the notes may be from before that was written. what
    // they say is wrong with a chain from before the log was cleared is settled too.
    private fun reconcile(chain: Int, told: Losses) {
        val n = notes()
        val known = n.told.atLeast(told)
        val now = n.copy(damage = if (n.chain < chain) null else n.damage, all = n.all.atLeast(known), told = known)
        if (now != n) note(now)
    }

    // what the log had told of by the end of a segment that was checked. its first entry says it,
    // at least. nothing else can pass for that: a quote within a text has a backslash before it.
    private fun toldIn(content: String): Losses {
        val line = content.split('\n').lastOrNull { "\"$TOLD\":" in it } ?: return Losses()
        try {
            return Losses.decode(JSONObject(line.drop(HASH_CHARS + 1)).getJSONArray(TOLD))
        } catch (_: JSONException) {
            throw Damaged("it does not say which losses it has told of")
        }
    }

    // check all of the log, and return its last `max` entries. copy, if given, gets all of it.
    // damaged or not, what was dropped is not in it, even if it could not be deleted.
    fun view(max: Int, copy: ByteArrayOutputStream? = null): View {
        var problem: String? = try { open(); notes().damage } catch (e: Damaged) { e.message }
        val all = segments()
        val bounds = boundsOf(all)
        val kept = all.filter { it.chain == bounds.chain && it.number >= bounds.oldest }
        var at = after
        var lines = emptyList<String>()
        for (s in kept) {
            val bytes = s.file.readBytes()
            copy?.write(bytes, 0, bytes.size)
            val content = String(bytes, Charsets.UTF_8)
            lines = (lines + content.trimEnd('\n').split('\n')).takeLast(max)
            if (problem != null) continue
            try {
                if (headOf(s).start != at) throw Damaged("entries after ${at.n} are missing")
                at = check(s, content, at)
            } catch (e: Damaged) {
                problem = e.message
            }
        }
        if (problem == null && at != end) problem = "the entries after ${at.n} are missing"
        checked = true
        if (problem != null) latch(Damaged(problem))
        return View(lines, after.n, end.n, end.hash, problem, undeleted, bounds.exact)
    }

    // this process knows them once it has opened the log, whatever has become of the files since.
    // if it never could, the newest segment says it, if at least its first entry is whole. if not,
    // an older one does, but then more may have been dropped since.
    private fun boundsOf(all: List<Segment>): Bounds {
        if (end != NOWHERE) return Bounds(chain, oldest, true)
        val newest = all.lastOrNull() ?: return Bounds(chain, oldest, true)
        for (s in all.asReversed()) {
            if (s.chain != newest.chain) break
            val head = try { wholeHeadOf(s) } catch (_: Exception) { continue }
            return Bounds(s.chain, head.oldest, s === newest)
        }
        return Bounds(newest.chain, 1, false)
    }

    // which of the texts are somewhere in the log.
    fun found(texts: Collection<String>): Set<String> {
        open()
        val found = HashSet<String>()
        for (s in segments()) if (s.chain == chain && s.number >= oldest) {
            val content = s.file.readText()
            texts.filterTo(found) { it in content }
        }
        return found
    }

    // start a new chain, whose first entry says that the old one was cleared, and where it
    // ended. the new one is on disk before anything of the old one is deleted, and from then on
    // it is the one that counts. if this is cut short after that, open deletes the rest. this is
    // the only way out of damage. retired: texts that go into that first entry, for found.
    // allRetired: those are all changes that a journal may have. if not, the ids of those that were
    // counted are still needed.
    //
    // the segments of the old chain are old files from then on. if there are too many of those
    // already, this fails before it makes any more, and the old log still counts. so clearing over
    // and over takes no more space than rotation may, and works again once they can be deleted.
    fun clear(retired: List<String>, allRetired: Boolean = true) {
        val old = try { view(0) } catch (_: Exception) { null }
        val lost = try { notes() } catch (_: Exception) { AuditNotes(all = Losses(uncertain = 1)) }
        try {
            makeDir()
            if (leftovers() >= MAX_UNDELETED) throw IOException("old segments cannot be deleted")
            // the new chain is later than any that the notes are about, and has told of all losses.
            // so what they say is settled from then on, even if they cannot be written.
            begin(maxOf(segments().lastOrNull()?.chain ?: 0, lost.chain) + 1, lost.all, CLEARED, listOf(
                "old_state" to (if (old == null) "unreadable" else if (old.problem != null) "damaged" else "whole"),
                "old_last" to (old?.last ?: 0L),
                "old_hash" to (old?.hash ?: ""),
                "old_lost" to lost.untold.commands + lost.untold.events,
                "retired" to JSONArray(retired),
            ))
            undo = false
            doubted = false
            checked = true
            // they do not count any more, but are still there if this fails.
            val counted = if (allRetired) emptyList() else lost.counted
            if (!note(AuditNotes(all = lost.all, told = lost.all, counted = counted, crowded = !allRetired && lost.crowded)))
                throw IOException("could not save the notes")
            undeleted = sweep(segments(), chain, oldest)
            reported = 0
            if (undeleted > 0) throw IOException("could not delete $undeleted files")
            sync(dir)
        } catch (e: Exception) {
            opened = false
            throw e
        }
    }

    // find the end of the chain. only the segment that is written to is checked here; view
    // checks all of them. an entry that does not end in a line break was never
    // reported as written, so it is cut off, which goes on record. anything else that is wrong
    // throws, and nothing is written then: it would hide the damage. that includes an end that
    // is not where this process left it, even if what is there is whole.
    private fun open() {
        if (opened) return
        makeDir()
        try { notesFile.reserve() } catch (_: Exception) {}
        val all = segments()
        if (all.isEmpty()) {
            if (end != NOWHERE) throw Damaged("all entries are missing")
            return begin(1, notes().told, STARTED, emptyList())
        }
        if (undo) cutBack()
        val last = all.last()
        val head = headOf(last)
        val bytes = last.file.readBytes()
        val whole = bytes.lastIndexOf('\n'.code.toByte()) + 1
        val content = String(bytes, 0, whole, Charsets.UTF_8)
        val at = check(last, content, head.start)
        if (end != NOWHERE && at != end) throw Damaged("the log ends at ${at.n}, and not at ${end.n}")
        reconcile(last.chain, toldIn(content))
        if (whole < bytes.size) {
            // noted first: once it is cut off, nothing else tells. it may have been noted already,
            // by a start that got no further.
            val n = notes()
            val more = bytes.size - whole - n.untold.cut
            if (more > 0) note(n.copy(all = n.all.copy(cut = n.all.cut + more)))
            truncate(last.file, whole.toLong())
        }
        // left behind by a clear, or a rotation, that was cut short.
        undeleted = sweep(all, last.chain, head.oldest)
        // the last rename may not have been synced.
        sync(dir)
        chain = last.chain
        segment = last.number
        size = whole.toLong()
        end = at
        oldest = head.oldest
        after = head.after
        opened = true
    }

    // remove what is left of an entry that failed.
    private fun cutBack() {
        val file = fileOf(chain, segment)
        if (file.length() > size) truncate(file, size)
        undo = false
        if (doubted) notes().let { note(it.copy(all = it.all.copy(uncertain = it.all.uncertain - 1))) }
        doubted = false
    }

    // go on in a new segment, and drop the oldest if there are too many. the new one says so
    // before anything is deleted. what could not be deleted is tried again each time; if too much
    // of it is left, this fails, and so the log does not grow without end.
    private fun rotate() {
        if (sweep(segments(), chain, oldest) >= MAX_UNDELETED) throw IOException("old segments cannot be deleted")
        val texts = keep()
        val first = if (texts == null) oldest else maxOf(oldest, segment + 2 - maxSegments)
        val before = if (first == oldest) after else headOf(Segment(chain, first, fileOf(chain, first))).start
        val fields: List<Pair<String, Any>> =
            if (texts == null || texts.isEmpty()) emptyList() else listOf("kept" to JSONArray(texts))
        create(chain, segment + 1, end, first, before, notes().told, Entry(SEGMENT, System.currentTimeMillis(), fields))
        undeleted = sweep(segments(), chain, oldest)
    }

    // for clear: sweep, also if the log is damaged, and open does not get that far. all of it is
    // about to be deleted, so what the newest segment says is good enough. if that cannot be read
    // either, only as many count as part of the log as are kept. returns how many are still there.
    private fun leftovers(): Int {
        val all = segments()
        val last = all.lastOrNull() ?: return 0
        val first = if (last.chain == chain) oldest
            else try { headOf(last).oldest } catch (_: Exception) { last.number + 1 - maxSegments }
        return sweep(all, last.chain, first)
    }

    // delete the segments that are no longer part of the log: those of other chains than this
    // one, and those before the oldest that is kept. returns how many are still there.
    private fun sweep(all: List<Segment>, chain: Int, oldest: Int): Int =
        all.count { (it.chain < chain || it.number < oldest) && !delete(it.file) && it.file.exists() }

    private fun begin(number: Int, told: Losses, kind: String, fields: List<Pair<String, Any>>) =
        create(number, 1, NOWHERE, 1, NOWHERE, told, Entry(kind, System.currentTimeMillis(), fields))

    // make a segment with its first entry. it gets its name only once it is on disk, so there
    // is never one without that entry. from the rename on it is the end of the log, also if the
    // sync after it fails: open does that again.
    private fun create(chain: Int, number: Int, start: Place, oldest: Int, after: Place, told: Losses, entry: Entry) {
        val place = listOf<Pair<String, Any>>(
            "chain" to chain, "segment" to number, "prev" to start.hash,
            "oldest" to oldest, "after" to after.n, "after_hash" to after.hash, TOLD to told.encode(),
        )
        val json = encode(start.n + 1, Entry(entry.kind, entry.at, place + entry.fields))
        val at = next(start, json)
        val bytes = "${at.hash} $json\n".toByteArray(Charsets.UTF_8)
        val made = File(dir, NEXT)
        FileOutputStream(made).use {
            it.write(bytes)
            it.fd.sync()
        }
        Os.rename(made.path, fileOf(chain, number).path)
        this.chain = chain
        segment = number
        size = bytes.size.toLong()
        end = at
        this.oldest = oldest
        this.after = after
        sync(dir)
        opened = true
    }

    // follow the chain through a segment, and return the place after it.
    private fun check(segment: Segment, content: String, start: Place): Place {
        if (!content.endsWith("\n")) throw Damaged("${segment.file.name} is cut short")
        var at = start
        for (line in content.dropLast(1).split('\n')) {
            val json = line.drop(HASH_CHARS + 1)
            at = next(at, json)
            if (line != "${at.hash} $json" || !json.startsWith("{\"n\":${at.n},"))
                throw Damaged("entry ${at.n} was changed, or one before it is missing")
        }
        return at
    }

    private fun headOf(segment: Segment): Head {
        val name = segment.file.name
        if (!segment.file.exists()) throw Damaged("$name is missing")
        val line = segment.file.bufferedReader().use { it.readLine() } ?: throw Damaged("$name is empty")
        try {
            val o = JSONObject(line.drop(HASH_CHARS + 1))
            if (o.getInt("chain") != segment.chain || o.getInt("segment") != segment.number)
                throw Damaged("$name is another segment")
            return Head(
                Place(o.getLong("n") - 1, o.getString("prev")),
                o.getInt("oldest"),
                Place(o.getLong("after"), o.getString("after_hash")),
            )
        } catch (_: JSONException) {
            throw Damaged("$name does not begin like a segment")
        }
    }

    // the same, but only if that entry is as it was written.
    private fun wholeHeadOf(segment: Segment): Head {
        val head = headOf(segment)
        val line = segment.file.bufferedReader().use { it.readLine() }
        val json = line.drop(HASH_CHARS + 1)
        if (line != "${next(head.start, json).hash} $json") throw Damaged("${segment.file.name} was changed")
        return head
    }

    private fun segments(): List<Segment> {
        val files = dir.listFiles() ?: throw IOException("could not list the audit log")
        return files.mapNotNull { file ->
            NAME.matchEntire(file.name)?.let { Segment(it.groupValues[1].toInt(), it.groupValues[2].toInt(), file) }
        }.sortedWith(compareBy<Segment>({ it.chain }, { it.number }))
    }

    private fun fileOf(chain: Int, number: Int) = File(dir, "%08d-%08d.log".format(Locale.ROOT, chain, number))

    private fun makeDir() {
        if (dir.isDirectory) return
        if (!dir.mkdirs()) throw IOException("could not make the audit log")
        dir.parentFile?.let { sync(it) }
    }

    private fun notes(): AuditNotes = noted ?: notesFile.read().also { noted = it }

    // false if it is not on disk. it still counts until the app ends.
    private fun note(notes: AuditNotes): Boolean {
        noted = notes
        return try { notesFile.write(notes); true } catch (_: Exception) { false }
    }

    // the first damage that is found in a chain stays, also after a restart.
    private fun latch(damage: Damaged) {
        val n = try { notes() } catch (_: Exception) { AuditNotes(all = Losses(uncertain = 1)) }
        val newest = try { segments().lastOrNull()?.chain ?: 0 } catch (_: IOException) { 0 }
        val about = maxOf(1, chain, newest)  // 1: the first one, if it has not begun yet
        if (n.damage == null || n.chain < about)
            note(n.copy(damage = (damage.message ?: "damaged").take(DAMAGE_CHARS), chain = about))
    }

    // the number has to come first: see check. android's JSONObject keeps the order.
    private fun encode(n: Long, entry: Entry): String {
        val o = JSONObject().put("n", n).put("t", entry.at).put("k", entry.kind)
        for ((key, value) in entry.fields) o.put(key, value)
        return o.toString()
    }

    private fun next(at: Place, json: String): Place {
        val hash = MessageDigest.getInstance("SHA-256").digest("${at.hash}\n$json".toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(HASH_CHARS)
        for (b in hash) hex.append(HEX[(b.toInt() shr 4) and 0xf]).append(HEX[b.toInt() and 0xf])
        return Place(at.n + 1, hex.toString())
    }

    private fun truncate(file: File, length: Long) = RandomAccessFile(file, "rw").use {
        it.setLength(length)
        it.fd.sync()
    }

    // as in StateFile: without this a new name might not survive a power loss.
    private fun sync(dir: File) {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    companion object {
        // so 8 MiB in all, about 30,000 entries.
        const val SEGMENT_BYTES = 512 * 1024L
        const val MAX_SEGMENTS = 16

        // that could not be deleted, besides those. with as many, nothing more is written, and the
        // log is not cleared either.
        const val MAX_UNDELETED = 4

        // changes that were counted as lost, and are remembered for as long as a journal may have
        // them. they have to fit into the notes. it takes the user, and a broken log, to make one.
        const val MAX_COUNTED = 150

        // the kinds of entry that the chain itself makes.
        const val STARTED = "log_started"
        const val CLEARED = "log_cleared"
        const val SEGMENT = "log_segment"
        const val REPAIRED = "log_repaired"
        const val UNDELETED = "log_undeleted"
        const val GAP = "gap"

        private const val TOLD = "told"
        private const val DAMAGE_CHARS = 150
        private const val HASH_CHARS = 64
        private const val HEX = "0123456789abcdef"
        private const val NEXT = "next"
        private val NAME = Regex("(\\d{8})-(\\d{8})\\.log")
        private val NOWHERE = Place(0, "0".repeat(HASH_CHARS))
    }
}
