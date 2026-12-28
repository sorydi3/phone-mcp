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
// leaves the last one as it was: there is nothing to put back. which file counts is kept apart
// from it (Anchor), so that an older one cannot take its place.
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
    // tryGive). if not, it fails. stands: whether what it was based on still holds, such as the token
    // of the request that it came from. it is asked with Access's lock held, up to the rename that
    // makes the change, also when that is tried again later. once it says no the offer is dropped for
    // good, like one that was overruled. saved: what to do once it is in force and safe on disk, and
    // only then. it comes before anything else is saved. neither of the two may wait or throw.
    class Offer(
        val client: String,
        val subject: String,
        val again: Boolean,
        val text: (Context) -> String,
        val fits: (State) -> Boolean = { true },
        val stands: () -> Boolean = { true },
        val saved: () -> Unit = {},
        val change: (State) -> State,
    )

    // what is wrong with the copy on disk.
    enum class Problem {
        UNREADABLE,  // it is damaged, not the last one, or could not be read, so no client is let in
        OLD_FORMAT,  // there is none, but there is one in the old format: no client is let in
        NOT_SAVED,   // something in force is not in it, or a power loss could undo it
    }

    private enum class Written { LANDED, FAILED, DROPPED }

    // how giving an offer ended, if it did not fail.
    enum class Given {
        SAVED,
        UNSYNCED,   // in force, and a restart finds it, but a power loss could undo it
        OVERRULED,  // a later change came first, or it does not stand any more, so it is not in force
    }

    private const val VERSION = 2
    private const val PLAIN_VERSION = 1  // not encrypted, and its tokens had no end: see Contents
    private const val DIGEST_CHARS = 64  // sha-256 in hex
    private const val KEY_JOURNAL = "journal"
    private const val KEY_SEALED = "sealed"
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

    // the changes that led to what is in force, except those that are known to be in the audit
    // log. used only with Access's lock, so that it always goes with inForce.
    private var journal = emptyList<AuditLog.Change>()

    // the changes that the file may have, or one before it that a power loss could bring back, or
    // that may still get into it. the audit log has to know of them until then (see tellGone).
    // used only with Access's lock.
    private val owed = LinkedHashSet<AuditLog.Change>()

    // held by whoever uses the disk. take it before Access's lock, never after. the seven
    // below are used only with it, but anyone may read `problem`.
    private val saving = Any()

    // what the file holds (nothing, if there is none yet), or null if that is not known, or if it
    // is in plain text and so has to be replaced in any case.
    private var onDisk: State? = null

    // the file is of PLAIN_VERSION.
    private var plain = false

    // whether it would survive a power loss, and is the only one that counts, for good: the anchor on
    // disk has its print and no other (see Anchor). false as soon as that may have changed.
    private var synced = false

    // the prints of what may be in the file now, or after a power loss, and may count then. never
    // that of a file that was refused: it must not count just because the user starts over. it gets
    // longer only if a new file is in place and its directory cannot be synced: then each of them
    // may come back. what never got there is not in it (see giveUp).
    private var possible = emptyList<String>()

    // the journal as it is in the file. it gets there with the state it led to, in one write, so
    // a crash cannot leave one without the other: the next start puts what is missing into the
    // audit log (see read). so no save has to wait for the log. what is done goes with the next
    // write, whatever that is for (see also forgetLogged).
    private var filed = emptyList<AuditLog.Change>()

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

    // read what is on disk, unless that was done. returns once it is in force. by then the audit
    // log has been handed what is in both journals: so it has that before it hears of any command.
    fun load(ctx: Context) {
        if (loaded()) return
        requireWorker()
        val first = synchronized(saving) {
            // the clock first: whether a token still works depends on it.
            if (loaded()) false else { WallClock.load(ctx); AppState.recover(ctx); read(ctx); note(); true }
        }
        if (!first) return
        if (synchronized(saving) { plain }) encryptPlain(ctx)
        AuditLog.started(ctx, state(ctx).clients.size)
        forgetSoon(ctx)
        onChanged?.invoke()
        if (problem != null) MimicService.instance?.tellStorageProblem()
    }

    // a version of the app before Vault has left its file. its clients are in force by now, each with
    // an end, and are saved again right away, so that their tokens are no longer there in plain
    // text. if that fails, it is a change that is not saved, like any other: the user is told, any
    // later save does it too, and the next start comes to the same ends.
    private fun encryptPlain(ctx: Context) {
        if (state(ctx).clients.isNotEmpty()) tell(ctx, R.string.dated_toast)
        try { save(ctx) } catch (_: NotSaved) {}
    }

    // hand something to the audit log after all that the journals had, also while another thread
    // is still loading them, or reads the file again (see retry): that is done with `saving` held.
    // submit must not wait, since saves would wait for it. false if the file cannot be read: then
    // more may come from it later.
    fun <T> afterRecovery(ctx: Context, submit: () -> T): Pair<T, Boolean> {
        requireWorker()
        load(ctx)
        AppState.recover(ctx)
        return synchronized(saving) { Pair(submit(), !unreadable || oldFormat) }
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
        val before = state(ctx)
        val next = change(state(ctx))
        waiting.removeAll(replaces)
        failed.removeAll(replaces)
        inForce = next
        Access.trustChanged()
        TokenStore.cancelPairing()
        val changes = AuditLog.changes(before, next)
        journal = unlogged() + changes
        owed.addAll(changes)
        AuditLog.changed(ctx, changes)  // does not wait
        unreadable = false  // the user goes on from here, and the save replaces the file
    }

    // what is not known to be in the audit log yet. call with Access's lock held.
    private fun unlogged(): List<AuditLog.Change> = journal.filterNot { it.done }

    // write what is in force to disk and wait for it, but not for the audit log: that may take
    // a while, and the next save, which may be that of a revocation, waits for this one to end.
    // the change is in the file for the log too (see filed).
    fun save(ctx: Context) {
        requireWorker()
        val done = synchronized(saving) { flush(ctx).also { note() } }
        onChanged?.invoke()
        if (!done) throw NotSaved()
    }

    // announce a change that gives access. nothing is given until give. that must follow, or
    // withdraw.
    fun offer(offer: Offer): Offer = Access.exclusive {
        TokenStore.cancelPairing()
        enqueue(offer)
    }

    // Redemption consumed its own code. It must keep the epoch it just captured.
    fun enqueue(offer: Offer): Offer {
        check(Access.held())
        val same = { o: Offer -> o.client == offer.client && o.subject == offer.subject }
        waiting.removeAll(same)
        failed.removeAll(same)
        waiting.add(offer)
        return offer
    }

    // drop an offer that was not given. it did not fail, so it is not listed as that, and
    // nobody can retry it.
    fun withdraw(offer: Offer) {
        Access.exclusive { waiting.remove(offer) }
    }

    // save an offer and then put it in force. an offer that was overruled meanwhile is
    // dropped, which is not a failure, but the caller must not take it for made. if it is
    // in force but not safe from a power loss, the user is told here, so whoever gives, in
    // the ui or not, cannot forget it. like save, it does not wait for the audit log.
    fun give(ctx: Context, offer: Offer): Given {
        requireWorker()
        val given = try {
            synchronized(saving) { tryGive(ctx, offer).also { if (it == Given.SAVED) offer.saved() }.also { note() } }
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
        tell(ctx, R.string.not_synced_toast)
        (ctx as? StateFile.Source)?.toldUnsynced()
    }

    private fun tell(ctx: Context, text: Int) {
        val app = ctx.applicationContext
        Handler(Looper.getMainLooper()).post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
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
    //
    // what the offer changes goes into the file with it, for the audit log (see filed), and
    // to the log itself once it is in force. if it was overruled after it had landed, it is
    // not logged, unless the app dies before the later change is saved: a restart then finds
    // the access in the file, and puts it in force, and in the log.
    private fun tryGive(ctx: Context, offer: Offer): Given? {
        while (true) {
            val (base, open) = Access.exclusive { if (wanted(offer)) Pair(state(ctx), unlogged()) else null }
                ?: return Given.OVERRULED
            if (!offer.fits(base)) return if (fail(offer)) null else Given.OVERRULED
            val next = offer.change(base)
            val changes = AuditLog.changes(base, next)
            val written = write(ctx, next, open + changes) { wanted(offer) && state(ctx) == base }
            if (written == Written.DROPPED) continue
            if (written == Written.FAILED) return if (fail(offer)) null else Given.OVERRULED
            val made = Access.exclusive {
                unreadable = false  // the file has been replaced
                val wanted = waiting.remove(offer)
                if (wanted) inForce = offer.change(state(ctx))
                if (wanted) Access.trustChanged()
                if (wanted) journal = unlogged() + changes
                owed.addAll(changes)
                if (wanted) AuditLog.changed(ctx, changes) else for (c in changes) c.done = true
                if (!wanted) AuditLog.overruled(changes)
                wanted
            }
            // if it was overruled, the later change has its own save, and its own report.
            if (!made) return Given.OVERRULED
            return if (synced) Given.SAVED else Given.UNSYNCED
        }
    }

    // whether an offer is still to be made. one that does not stand is dropped here, and does not come
    // back if it would stand again. call with Access's lock held.
    private fun wanted(offer: Offer): Boolean {
        if (offer in waiting && !offer.stands()) waiting.remove(offer)
        return offer in waiting
    }

    // false if the offer was overruled: then it is of no interest that it failed.
    private fun fail(offer: Offer): Boolean = Access.exclusive { wanted(offer) && waiting.remove(offer) && failed.add(offer) }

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
        val (now, open) = Access.exclusive { Pair(state(ctx), unlogged()) }
        if (now == onDisk && synced) return true
        return write(ctx, now, open) { true } == Written.LANDED && synced
    }

    // take what is done out of the journals on disk, this one and that of AppState. false if
    // that failed, or if the file cannot be read: nobody knows then what is in it.
    fun forgetLogged(ctx: Context): Boolean {
        requireWorker()
        load(ctx)
        val before = problem
        val gone = synchronized(saving) { rewrite(ctx).also { note() } }
        val switchesGone = AppState.forgetLogged(ctx)
        if (problem != before) onChanged?.invoke()
        return gone && switchesGone
    }

    // call with `saving` held. if there are only old files, there is no journal. true only if the
    // old journal would not come back after a power loss either.
    private fun rewrite(ctx: Context): Boolean {
        if (unreadable) return oldFormat
        if (onDisk != null && synced && filed.none { it.done }) {
            tellGone(filed)
            return true
        }
        val (now, open) = Access.exclusive { Pair(state(ctx), unlogged()) }
        return write(ctx, now, open) { true } == Written.LANDED && synced
    }

    // the file is safe, and has the journal `open`. a change that is done and not in there will
    // not get into a later one either (see unlogged), so the audit log need not remember it. call
    // with `saving` held: nobody else is about to write a journal then.
    private fun tellGone(open: List<AuditLog.Change>) {
        val gone = Access.exclusive { owed.filter { it.done && it !in open }.also { owed.removeAll(it.toSet()) } }
        AuditLog.forgotten(AuditLog.Journal.CLIENTS, gone)
    }

    // the same, once what this start has recovered is in the log. it has a thread of its own,
    // since the log may take as long as it likes. if it fails, the next save does it.
    private fun forgetSoon(ctx: Context) {
        val forget = Runnable {
            try {
                AuditLog.awaitIdle()
                forgetLogged(ctx)
            } catch (_: Exception) {}
        }
        Thread(forget, "journal").apply { isDaemon = true }.start()
    }

    // replace the file, unless `wanted` says otherwise. call with `saving` held, but not
    // Access's lock: that is taken only for `wanted` and the rename, so that no change of
    // what is in force falls between them. if only the last step fails, the file has been
    // replaced, and a restart finds the new state: it counts as such, but is not safe from
    // a power loss. open: the journal that goes with the state, taken in the same moment.
    //
    // the anchor has to follow. if the app dies
    //   before expect is done: the old file is there, and counts. so it does if expect fails.
    //   between that and the rename: the old file is there, and still counts.
    //   between the rename and pin: either is there, and both count. the next start pins it.
    //   after pin: only the new one counts.
    // a change is not reported as saved before pin, so what was reported cannot be undone by
    // putting an older file back, and no crash leaves a file that does not count. the journal is in
    // the file, so it counts, or does not, together with its state.
    //
    // from expect on the anchor may have a content that never gets into the file, also if expect
    // fails halfway. so nothing is synced then until either the new file is pinned, or the anchor is
    // as it was (see giveUp): or the next save would find nothing to do, and leave it there.
    private fun write(ctx: Context, state: State, open: List<AuditLog.Change>, wanted: () -> Boolean): Written {
        val file = file(ctx)
        val content = try {
            encode(state, open).also { file.prepare(it) }
        } catch (_: Exception) {
            return Written.FAILED
        }
        val print = printOf(content)
        val before = possible
        val safe = synced
        synced = false
        possible = before + print
        // true from just before the rename on, however that ends.
        var renaming = false
        val landed = try {
            anchor(ctx).expect(possible)
            Access.exclusive { wanted().also { if (it) { renaming = true; file.land() } } }
        } catch (_: Exception) {
            null
        }
        if (landed != true) {
            giveUp(ctx, file, print, before, safe, renaming)
            return if (landed == null) Written.FAILED else Written.DROPPED
        }
        onDisk = state
        plain = false
        filed = open
        synced = sync(file) && pin(ctx, print)
        if (synced) tellGone(open)
        // the user has started over. until that is safe the old files stay, so that they are
        // still reported if it is lost.
        if (synced && oldFormat) {
            deleteOldFiles(ctx)
            oldFormat = false
        }
        return Written.LANDED
    }

    // the new content did not get into the file, so it must not count: it may give access that the
    // user was told is not given, or has denied since. the anchor goes back to what it had before,
    // which is only the file in place if that was safe. if this fails, nothing is synced, and the next
    // save, also of the same state, writes a new file and pins that.
    //
    // only the rename could have put it in place. if that was never tried (the offer was overruled, or
    // the anchor could not be written), it is out of `possible` without a look at the file, which may
    // not be readable just now. if it was tried (renaming), its error may not say what the disk has
    // done, so the file is looked at: if the content is there after all, or nobody can tell, it stays,
    // or a file that is in place might not count. the next save that works sorts that out.
    private fun giveUp(
        ctx: Context, file: StateFile, print: String, before: List<String>, safe: Boolean, renaming: Boolean,
    ) {
        if (renaming) {
            val there = try { printOf(file.read()) } catch (_: Exception) { return }
            if (there == print) return
        }
        possible = before
        file.discard()
        synced = try { anchor(ctx).expect(before); safe } catch (_: Exception) { false }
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

    // from here on only the file with that print counts. call only once it is safe: a power loss
    // that brought back another one would leave nobody in. as it is safe, no older one can come back,
    // so none has to count in the next save either, even if this fails: then the anchor on disk still
    // has them, until that save.
    private fun pin(ctx: Context, print: String): Boolean {
        possible = listOf(print)
        return try { anchor(ctx).pin(print); true } catch (_: Exception) { false }
    }

    // when the app starts: whether only the file with that print counts, for good. that the anchor
    // says so is not enough. its last change may have been renamed, but not synced, and then a power
    // loss would bring back the one before it, which may have an older file. so it is synced here, or
    // else made again.
    private fun settle(ctx: Context, anchored: List<String>?, print: String): Boolean {
        val only = anchored == listOf(print)
        return only && syncAnchor(ctx) || pin(ctx, print)
    }

    private fun syncAnchor(ctx: Context): Boolean = try { anchor(ctx).sync(); true } catch (_: Exception) { false }

    // put what is on disk in force. call with `saving` held. if it cannot be read, nobody is
    // let in. false then.
    private fun read(ctx: Context): Boolean {
        val found = try { find(ctx) } catch (_: Exception) { null }
        Access.exclusive {
            // before anyone can go by the clients. it does not wait. old files have no journal, and
            // a file that cannot be read may have one.
            if (found != null || oldFormat) AuditLog.recover(ctx, AuditLog.Journal.CLIENTS, filed)
            if (found != null) owed.addAll(filed)
            if (found != null) journal = filed + unlogged()
            // unless the user has changed something since it could not be read.
            if (inForce == null || unreadable) {
                inForce = found ?: EMPTY
                if (unreadable && found != null) {
                    Access.trustChanged()
                    TokenStore.cancelPairing()
                }
                unreadable = found == null
                if (found != null) TokenStore.reserve(found.clients)
                // that their tokens have an end now is a change, and is saved and logged like one.
                if (found != null && plain) {
                    val dated = AuditLog.dated(found.clients)
                    journal = unlogged() + dated
                    owed.addAll(dated)
                    AuditLog.changed(ctx, dated)
                }
            }
        }
        return !unreadable
    }

    // once there is a file, only that counts, readable or not. if there is none, there are no
    // clients yet, unless there are old files: those are not imported, and that is for the
    // user to know and not to be passed over, so it throws as for a damaged file.
    //
    // once there is an anchor, only what it has counts: neither an older file, nor one in plain text
    // unless its replacement was interrupted, nor that the file is gone. there is none only until the
    // first start of a version that knows of it. what is there then can only be in plain text, or
    // nothing: an encrypted file without an anchor has lost it.
    private fun find(ctx: Context): State {
        val file = file(ctx)
        oldFormat = false
        plain = false
        possible = emptyList()  // in case the anchor cannot be read
        val anchored = anchor(ctx).read()
        possible = anchored ?: emptyList()
        val content = file.read()
        val print = printOf(content)
        check(anchored == null || print in anchored) { "not what was saved last" }
        if (content != null) {
            val found = contents(content)
            check(anchored != null || found.plain) { "the anchor is gone" }
            val state = decode(found)
            filed = decodeJournal(found)
            plain = found.plain
            onDisk = if (plain) null else state
            possible = anchored ?: listOf(print)
            // one in plain text is about to be replaced (see encryptPlain), and that pins the new one.
            synced = !plain && sync(file) && settle(ctx, anchored, print)
            return state
        }
        possible = anchored ?: listOf(print)
        oldFormat = hasOldFiles(ctx)
        check(!oldFormat) { "only data in the old format" }
        // an earlier version may have died in its first save, and left tokens there in plain text. it
        // never counts, and nothing else would replace it before there is something to save.
        file.discard()
        onDisk = EMPTY
        synced = settle(ctx, anchored, print)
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

    private fun anchor(ctx: Context): Anchor =
        (ctx as? StateFile.Source)?.anchor ?: Anchor(ctx.applicationContext.dataDir)

    // stands for a content of the file, or for there being none, in the anchor. no two saves have the
    // same one, not even of the same state: each is encrypted with another iv.
    private fun printOf(content: ByteArray?): String = if (content == null) Anchor.NONE else digest(content)

    // what a file has in it, decrypted. plain: it was not encrypted, and its clients do not say when
    // they expire, since an earlier version of the app has written it. such a file is read, or
    // everyone would have to pair again, but none is ever written (see encryptPlain), and none
    // counts any more once an encrypted one was saved (see find).
    internal class Contents(val all: JSONObject, val plain: Boolean)

    private fun encode(state: State, open: List<AuditLog.Change>): ByteArray {
        val rules = JSONObject()
        for ((id, list) in state.rules) rules.put(id, Permissions.encode(list))
        return pack(JSONObject()
            .put("clients", TokenStore.encode(state.clients)).put("rules", rules)
            .put(Blocklist.KEY, Blocklist.encode(state.blocks))
            .put(KEY_JOURNAL, AuditLog.encode(open)))
    }

    // a line with the sha-256 of the rest, and then json, which has all that was given, encrypted.
    // the hash is not a secret: it tells damage from a key that is lost. only if the file is not
    // one that can still be read may a new key take the place of one that does not work.
    internal fun pack(all: JSONObject): ByteArray {
        val sealed = Vault.seal(all.toString().toByteArray(Charsets.UTF_8), replace = onDisk == null)
        val json = JSONObject().put("version", VERSION).put(KEY_SEALED, sealed).toString().toByteArray(Charsets.UTF_8)
        return (digest(json) + "\n").toByteArray(Charsets.UTF_8) + json
    }

    // the reverse. throws if the content is not exactly what pack made, or if it cannot be decrypted.
    internal fun contents(content: ByteArray): Contents {
        check(content.size > DIGEST_CHARS && content[DIGEST_CHARS] == '\n'.code.toByte()) { "cut short" }
        val json = content.copyOfRange(DIGEST_CHARS + 1, content.size)
        check(String(content, 0, DIGEST_CHARS, Charsets.UTF_8) == digest(json)) { "damaged" }
        val outer = JSONObject(String(json, Charsets.UTF_8))
        val version = outer.getInt("version")
        if (version == PLAIN_VERSION) return Contents(outer, plain = true)
        check(version == VERSION) { "unknown version" }
        val opened = Vault.open(outer.getJSONObject(KEY_SEALED))
        return Contents(JSONObject(String(opened, Charsets.UTF_8)), plain = false)
    }

    // throws if it is not what encode made, or its clients or rules are ambiguous.
    private fun decode(contents: Contents): State {
        val all = contents.all
        val saved = all.getJSONObject("rules")
        val rules = saved.keys().asSequence().associateWith { Permissions.decode(saved.getJSONArray(it)) }
        Permissions.requireDistinct(rules)
        val clients = TokenStore.decode(all.getJSONArray("clients"), dated = !contents.plain)
        TokenStore.requireDistinct(clients)
        return State(clients, rules, Blocklist.decode(all))
    }

    // only for contents that decode has accepted. a file from before there was a journal has none.
    private fun decodeJournal(contents: Contents): List<AuditLog.Change> {
        val all = contents.all
        return if (all.has(KEY_JOURNAL)) AuditLog.decode(all.getJSONArray(KEY_JOURNAL)) else emptyList()
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
