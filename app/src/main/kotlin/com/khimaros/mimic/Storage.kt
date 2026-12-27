package com.khimaros.mimic

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// who may do what (the clients of TokenStore, the rules of Permissions): what is in force
// now, and its copy on disk. requests go only by what is in force.
//
// a change that takes access away is in force at once (take), and is then saved (save).
// one that gives access is only an offer until it is saved (offer), and is in force after
// that (give). either way success is reported only once the change is on disk, so a crash
// cannot undo what the user was told is done.
//
// the disk has all of it in one file, which is only ever replaced as a whole (StateFile).
// so a restart finds one state that was saved, never a mix of two, and a save that fails
// leaves the last one as it was: there is nothing to put back.
//
// what is in force changes under Access's lock. the disk is slow and the main thread takes
// that lock, so neither the lock nor the main thread may be held up by reading, writing, or
// syncing. the one step under the lock is the rename that puts a finished file in place: it
// has to go together with the last check of what is in force (see write).
object Storage {
    class NotSaved : RuntimeException("could not save the change to storage")

    // the clients, the rules of each by its id, and the user's changes to the blocklist.
    // never modified, only replaced.
    data class State(
        val clients: List<TokenStore.Record>,
        val rules: Map<String, List<Permissions.Rule>>,
        val blocks: Blocklist.Edits,
    )

    // a change that would give access. a later change to the same subject of the same
    // client replaces it, even while it is being saved, and so does a later denial that
    // covers its subject (see Permissions.Rule.overrules). again: whether it still makes
    // sense to try it later. text tells the user what did not happen. fits: whether it can
    // be made on top of a state, which may be another than when it was announced (see
    // tryGive). if not, it fails.
    class Offer(
        val client: String,
        val subject: String,
        val again: Boolean,
        val text: (Context) -> String,
        val fits: (State) -> Boolean = { true },
        val change: (State) -> State,
    )

    // what is wrong with the copy on disk.
    enum class Problem {
        UNREADABLE,  // it is damaged, or could not be read, so no client is let in
        OLD_FORMAT,  // there is none, but there is one in the old format: no client is let in
        NOT_SAVED,   // something in force is not in it, or a power loss could undo it
    }

    private enum class Written { LANDED, FAILED, DROPPED }

    // how giving an offer ended, if it did not fail.
    enum class Given {
        SAVED,
        UNSYNCED,   // in force, and a restart finds it, but a power loss could undo it
        OVERRULED,  // a later change came first, so it is not in force
    }

    private const val VERSION = 1
    private const val DIGEST_CHARS = 64  // sha-256 in hex
    private val EMPTY = State(emptyList(), emptyMap(), Blocklist.Edits())

    // the preference files that had the clients and their rules before there was StateFile.
    // they are never read: that they are there is all that counts, and only without a
    // StateFile (see find).
    private val OLD_FILES = listOf("auth", "perms")

    // null until loaded. written under Access's lock.
    @Volatile private var inForce: State? = null

    // what is on disk could not be read, and nothing has been changed since: inForce is
    // empty only because of that. written under Access's lock.
    @Volatile private var unreadable = false

    // held by whoever uses the disk. take it before Access's lock, never after. the four
    // below are used only with it, but anyone may read `problem`.
    private val saving = Any()

    // what the file holds (nothing, if there is none yet), or null if that is not known.
    private var onDisk: State? = null

    // whether it would survive a power loss.
    private var synced = false

    // nothing could be read because there are only OLD_FILES. they are deleted when the user
    // starts over.
    private var oldFormat = false

    // as of the last use of the disk.
    @Volatile private var problem: Problem? = null

    // offers not yet in force, and those that could not be saved and that the user has not
    // dealt with. an offer is in one of them at most, and moves from one to the other in
    // one step, under Access's lock: whoever finds it in `failed` may take it from there,
    // and nobody else is still busy with it.
    private val waiting = LinkedHashSet<Offer>()
    private val failed = LinkedHashSet<Offer>()

    // called, on any thread and without locks, after loading and after each attempt to
    // save a change.
    @Volatile var onChanged: (() -> Unit)? = null

    // reads the disk the first time. where that is not allowed, load must have been called.
    fun state(ctx: Context): State = inForce ?: run { load(ctx); checkNotNull(inForce) }

    fun loaded(): Boolean = inForce != null

    // read what is on disk, unless that was done. returns once it is in force.
    fun load(ctx: Context) {
        if (loaded()) return
        requireWorker()
        val first = synchronized(saving) {
            if (loaded()) false else { read(ctx); note(); true }
        }
        if (!first) return
        onChanged?.invoke()
        if (problem != null) MimicService.instance?.tellStorageProblem()
    }

    fun problem(): Problem? = problem

    // the changes that were not made because they could not be saved.
    fun failures(): List<Offer> = Access.exclusive { failed.toList() }

    fun dismissFailures() = Access.exclusive { failed.clear() }

    // call before the first step, so that a misplaced call changes nothing.
    fun requireWorker() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "the disk would block the main thread" }
        check(!Access.held()) { "the disk would block everyone who needs the access lock" }
    }

    // make a change that takes access away. call with the lock held, and then save
    // without it. `replaces` picks the offers that this change comes after and overrules.
    fun take(ctx: Context, replaces: (Offer) -> Boolean, change: (State) -> State) {
        check(Access.held()) { "a change needs the access lock" }
        val next = change(state(ctx))
        waiting.removeAll(replaces)
        failed.removeAll(replaces)
        inForce = next
        unreadable = false  // the user goes on from here, and the save replaces the file
    }

    // write what is in force to disk and wait for it.
    fun save(ctx: Context) {
        requireWorker()
        val done = synchronized(saving) { flush(ctx).also { note() } }
        onChanged?.invoke()
        if (!done) throw NotSaved()
    }

    // announce a change that gives access. nothing is given until give, which must follow.
    fun offer(offer: Offer): Offer = Access.exclusive {
        val same = { o: Offer -> o.client == offer.client && o.subject == offer.subject }
        waiting.removeAll(same)
        failed.removeAll(same)
        waiting.add(offer)
        offer
    }

    // save an offer and then put it in force. an offer that was overruled meanwhile is
    // dropped, which is not a failure, but the caller must not take it for made. if it is
    // in force but not safe from a power loss, the user is told here, so whoever gives, in
    // the ui or not, cannot forget it.
    fun give(ctx: Context, offer: Offer): Given {
        requireWorker()
        val given = try {
            synchronized(saving) { tryGive(ctx, offer).also { note() } }
        } catch (e: Throwable) {
            fail(offer)
            throw e
        }
        onChanged?.invoke()
        if (given == null) throw NotSaved()
        if (given == Given.UNSYNCED) tellUnsynced(ctx)
        return given
    }

    // a toast needs neither the ui nor the accessibility service: a client may have paired
    // over http without either.
    private fun tellUnsynced(ctx: Context) {
        val app = ctx.applicationContext
        Handler(Looper.getMainLooper()).post { Toast.makeText(app, R.string.not_synced_toast, Toast.LENGTH_LONG).show() }
        (ctx as? StateFile.Source)?.toldUnsynced()
    }

    // null if it could not be saved. call with `saving` held.
    //
    // the offer is written together with all that is in force. more access may be taken away
    // at any moment, since that does not wait for `saving`. if it is before the new file
    // lands, nothing has happened on disk, and this starts over with that change included.
    // it cannot come between the check for that and the landing: write has the lock for both.
    // once the file has landed the offer is made; what is taken away from then on is a later
    // change, on top of it, and its own save puts it on disk.
    //
    // clients that could not be read may have been recovered since the offer was announced
    // (see retry), so whether it still fits is checked here. it cannot stop fitting later:
    // reading, and giving other offers, need `saving`, so until this is done access is only
    // taken away.
    private fun tryGive(ctx: Context, offer: Offer): Given? {
        while (true) {
            val base = Access.exclusive { if (offer in waiting) state(ctx) else null } ?: return Given.OVERRULED
            if (!offer.fits(base)) return if (fail(offer)) null else Given.OVERRULED
            val written = write(ctx, offer.change(base)) { offer in waiting && state(ctx) == base }
            if (written == Written.DROPPED) continue
            if (written == Written.FAILED) return if (fail(offer)) null else Given.OVERRULED
            val made = Access.exclusive {
                unreadable = false  // the file has been replaced
                val wanted = waiting.remove(offer)
                if (wanted) inForce = offer.change(state(ctx))
                wanted
            }
            // if it was overruled, the later change has its own save, and its own report.
            if (!made) return Given.OVERRULED
            return if (synced) Given.SAVED else Given.UNSYNCED
        }
    }

    // false if the offer was overruled: then it is of no interest that it failed.
    private fun fail(offer: Offer): Boolean = Access.exclusive { waiting.remove(offer) && failed.add(offer) }

    // try again to read what could not be read, to save what could not be saved, and to
    // make the changes that failed. one that makes no sense later stays listed until it is
    // dismissed.
    fun retry(ctx: Context) {
        requireWorker()
        load(ctx)
        var done = synchronized(saving) { ((!unreadable || read(ctx)) && flush(ctx)).also { note() } }
        for (offer in if (done) failures() else emptyList()) {
            // it may have been overruled, or taken by another retry, since the list was made.
            val wanted = Access.exclusive { offer.again && failed.remove(offer) && waiting.add(offer) }
            if (wanted) try { give(ctx, offer) } catch (_: NotSaved) { done = false }
        }
        onChanged?.invoke()
        if (!done) throw NotSaved()
    }

    // make the file match what is in force. call with `saving` held. what could not be
    // read is not replaced until the user has changed something.
    private fun flush(ctx: Context): Boolean {
        if (unreadable) return false
        val now = state(ctx)
        if (now == onDisk && synced) return true
        return write(ctx, now) { true } == Written.LANDED && synced
    }

    // replace the file, unless `wanted` says otherwise. call with `saving` held, but not
    // Access's lock: that is taken only for `wanted` and the rename, so that no change of
    // what is in force falls between them. if only the last step fails, the file has been
    // replaced, and a restart finds the new state: it counts as such, but is not safe from
    // a power loss.
    private fun write(ctx: Context, state: State, wanted: () -> Boolean): Written {
        val file = file(ctx)
        try {
            file.prepare(encode(state))
            val landed = Access.exclusive { wanted().also { if (it) file.land() } }
            if (!landed) return Written.DROPPED
        } catch (_: Exception) {
            return Written.FAILED
        }
        onDisk = state
        synced = sync(file)
        // the user has started over. until that is safe the old files stay, so that they are
        // still reported if it is lost.
        if (synced && oldFormat) {
            deleteOldFiles(ctx)
            oldFormat = false
        }
        return Written.LANDED
    }

    // tried once, and it does not matter if it fails: the new file is there by now, so what
    // is left is ignored.
    private fun deleteOldFiles(ctx: Context) {
        for (name in OLD_FILES) try { ctx.applicationContext.deleteSharedPreferences(name) } catch (_: Exception) {}
    }

    // whether there are any, whatever is in them. android keeps a backup beside each while it
    // writes, and after a crash that may be all there is. throws if it cannot tell.
    private fun hasOldFiles(ctx: Context): Boolean {
        val dir = File(ctx.applicationContext.dataDir, "shared_prefs")
        return OLD_FILES.flatMap { listOf("$it.xml", "$it.xml.bak") }.any { !StateFile.absent(File(dir, it)) }
    }

    private fun sync(file: StateFile): Boolean = try { file.sync(); true } catch (_: Exception) { false }

    // put what is on disk in force. call with `saving` held. if it cannot be read, nobody is
    // let in. false then.
    private fun read(ctx: Context): Boolean {
        val found = try { find(ctx) } catch (_: Exception) { null }
        Access.exclusive {
            // unless the user has changed something since it could not be read.
            if (inForce == null || unreadable) {
                inForce = found ?: EMPTY
                unreadable = found == null
                if (found != null) TokenStore.reserve(found.clients)
            }
        }
        return !unreadable
    }

    // once there is a file, only that counts, readable or not. if there is none, there are no
    // clients yet, unless there are old files: those are not imported, and that is for the
    // user to know and not to be passed over, so it throws as for a damaged file.
    private fun find(ctx: Context): State {
        val file = file(ctx)
        oldFormat = false
        val content = file.read()
        if (content != null) {
            val state = decode(content)
            onDisk = state
            synced = sync(file)
            return state
        }
        oldFormat = hasOldFiles(ctx)
        check(!oldFormat) { "only data in the old format" }
        onDisk = EMPTY
        synced = true
        return EMPTY
    }

    // call with `saving` held, after using the disk.
    private fun note() {
        problem = when {
            unreadable -> if (oldFormat) Problem.OLD_FORMAT else Problem.UNREADABLE
            inForce == onDisk && synced -> null
            else -> Problem.NOT_SAVED
        }
    }

    private fun file(ctx: Context): StateFile =
        (ctx as? StateFile.Source)?.stateFile ?: StateFile(ctx.applicationContext.filesDir)

    // a line with the sha-256 of the rest, and then json. the hash is not a secret: it is
    // there to notice damage that is still json, such as a denial that is gone.
    private fun encode(state: State): ByteArray {
        val rules = JSONObject()
        for ((id, list) in state.rules) rules.put(id, Permissions.encode(list))
        val json = JSONObject().put("version", VERSION)
            .put("clients", TokenStore.encode(state.clients)).put("rules", rules)
            .put(Blocklist.KEY, Blocklist.encode(state.blocks))
            .toString().toByteArray(Charsets.UTF_8)
        return (digest(json) + "\n").toByteArray(Charsets.UTF_8) + json
    }

    // throws if the content is not exactly what encode made, or its clients or rules are
    // ambiguous.
    private fun decode(content: ByteArray): State {
        check(content.size > DIGEST_CHARS && content[DIGEST_CHARS] == '\n'.code.toByte()) { "cut short" }
        val json = content.copyOfRange(DIGEST_CHARS + 1, content.size)
        check(String(content, 0, DIGEST_CHARS, Charsets.UTF_8) == digest(json)) { "damaged" }
        val all = JSONObject(String(json, Charsets.UTF_8))
        check(all.getInt("version") == VERSION) { "unknown version" }
        val saved = all.getJSONObject("rules")
        val rules = saved.keys().asSequence().associateWith { Permissions.decode(saved.getJSONArray(it)) }
        Permissions.requireDistinct(rules)
        val clients = TokenStore.decode(all.getJSONArray("clients"))
        TokenStore.requireDistinct(clients)
        return State(clients, rules, Blocklist.decode(all))
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
