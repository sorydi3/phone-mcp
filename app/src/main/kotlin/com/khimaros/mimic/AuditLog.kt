package com.khimaros.mimic

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// what was decided about access, for the user to look back at: which client asked for which
// command on which app, and what came of it; and every change to the clients, their rules,
// the blocklist, and the surfaces. the files, and how tampering shows, are in AuditChain.
//
// never in it: tokens, pairing codes, the arguments of a command (so no typed text, search
// query, or address), or anything read off the screen. an entry is put together only here,
// from the few values that the functions below take. two of those come from a client, its
// label and the target. they are cut down to what a label or a package name looks like, but
// that cannot tell whether a client has put something secret into them.
//
// each entry is synced to disk by itself. a command that needs permission waits for that
// before it runs, and does not run if it fails: a client could otherwise fill the disk, and
// then act unseen. what takes access away, or refuses it, never waits on the log being fine: a
// broken log must not keep the user from revoking a client. nor does what the user does in the
// ui. entries lost that way are counted, and the next one that can be written says how many are
// missing (see AuditChain.missed). a change is added after a restart all the same (see Change).
//
// a client may ask ten times per second, so what lets nothing through is not written each time:
// see tally.
//
// clients cannot read or clear the log: no command, route, or tool leads here, and mimic's
// own screen shows it only to the user (see NodeTree.secret).
object AuditLog {
    const val ERROR = "audit_unavailable: the device could not record this command, so it was not run"

    // what became of a command. it is about whether the command was let through, not about how
    // it went. if there are several entries with one request id, the last one counts.
    const val EXEMPT = "exempt"            // needs no permission: status
    const val ALLOWED = "allowed"          // by a live session for this client and app
    const val DENIED = "denied"            // by policy or a saved denial
    const val APPROVED = "approved"        // by the user, when asked
    const val USER_DENIED = "user_denied"  // by the user, when asked
    const val NO_ANSWER = "no_answer"      // the user was asked, and has not answered
    const val NOT_ASKED = "not_asked"      // the user could not be asked
    const val BLOCKED = "blocked"          // a blocked app is the target, or on screen
    const val REFUSED = "refused"          // for another reason, such as mimic's own screen
    const val INVALID = "invalid"          // no such command, or the arguments make no sense
    const val REVOKED = "revoked"          // the client or the surface was turned off, or its token expired, meanwhile
    const val EXPIRED = "expired"          // let through, but too late, so nothing was done

    // those that let a command through.
    private val ADMISSIONS = setOf(ALLOWED, APPROVED)

    // those that are not written each time, unless they follow another entry of the same request.
    // the rest let something through, or take the user to come about.
    private val TALLIED = setOf(EXEMPT, DENIED, BLOCKED, REFUSED, INVALID, NOT_ASKED)

    private val COMMANDS = setOf(
        Cmd.DUMP, Cmd.FIND, Cmd.TAP, Cmd.LONG_PRESS, Cmd.SWIPE, Cmd.CLICK, Cmd.SET_TEXT, Cmd.GLOBAL,
        Cmd.SCROLL, Cmd.WAIT, Cmd.LAUNCH, Cmd.SCREENSHOT, Cmd.STATUS, Cmd.PACKAGES,
    )

    private const val DIR = "audit"
    private const val COMMAND = "command"
    private const val TOKEN_EXPIRED = "token_expired"
    private const val LABEL_MAX = 64
    private const val TARGET_MAX = 255
    private const val ID_BYTES = 8

    // how long a command waits for its entry. one that has not got it by then does not run. over
    // intents it also has to be there before the broadcast window ends.
    private const val WAIT_MS = 5_000L

    // before an export that may have more in it than the log. it is no entry: those begin with a hash.
    private const val UNBOUNDED = "# damaged: it is not known where this log begins. the first entries " +
        "may be old ones that were dropped from it and could not be deleted.\n"

    // the same refusal, or status, of a client is written once in this time, and otherwise only
    // counted. how many different ones are kept track of; any more are written each time.
    private const val TALLY_MS = 60_000L
    private const val TALLIES_MAX = 512

    // the same time for an expired token. longer: whoever has one may do nothing, and so may not
    // take up much of the log either.
    private const val TOKEN_TALLY_MS = 60 * 60_000L

    // targets that are not a package name: see Commands and Permissions.
    private val OTHER_TARGETS = setOf(Permissions.TARGET_ANY, "android", "(screen)", "(intent)")

    private val rng = SecureRandom()

    // the only thread that uses the files. it never takes Access's lock or waits for Storage or
    // AppState, so whoever has those may post to it.
    private val writer = ScheduledThreadPoolExecutor(
        1, ThreadFactory { task -> Thread(task, "audit").apply { isDaemon = true } },
    )

    // where changes are kept until they are in the log: with the clients (see Storage), and with
    // the switches (see AppState).
    enum class Journal { CLIENTS, SWITCHES }

    // the six below are used only on the writer.
    private var chain: AuditChain? = null
    private val tallies = HashMap<String, Tally>()

    // the changes that a journal on disk may still have, whether they are in the log or not. it
    // takes the user to make one, and they go when the journal is saved without them (see
    // forgotten), so there are never many.
    private val tried = LinkedHashSet<Change>()

    // those of them for which it is not known yet whether the log has them.
    private val unchecked = LinkedHashSet<Change>()

    // those from an earlier run of the app that are still to be found in the log, or added to it.
    // one leaves only when either has worked: see settle.
    private val pending = LinkedHashSet<Change>()

    // the journals that have not been read yet, so nobody knows what is in them.
    private val unread = Journal.values().toMutableSet()

    // whether the last entry could not be written, whether anything was left in `pending` after the
    // last try, and whether the user has been told of either. used only on the writer.
    private var unwritten = false
    private var unsettled = false
    private var told = false

    // one of the first two: no command that needs permission runs meanwhile. see tell.
    @Volatile var failing = false
        private set

    // one request for a command, up to the point where it runs or is turned down. its id is on all
    // of its entries, since those of others may come between them. endBy
    // (SystemClock.uptimeMillis): nothing waits for the disk for longer than that.
    class Command(
        private val ctx: Context, private val client: TokenStore.Record, private val via: String, action: String,
        private val endBy: Long,
    ) {
        private val cmd = if (action in COMMANDS) action else "unknown"
        private val cls = ActionClass.of(action)
        private val request = randomId()
        private var logged = false

        // the app, once it is known.
        var target: String? = null

        // waits until it is on disk. false if it is not, or not in time: then it may still get
        // there, so a command that would have been let through is said not to have run.
        fun log(outcome: String, scope: Permissions.Scope? = null): Boolean {
            Storage.requireWorker()
            val made = compose(outcome, scope)
            val key = "${client.id} $via $cmd ${target?.let { app(it) }} $outcome"
            val alone = !logged
            logged = true
            val task = writer.submit(Callable {
                if (alone && outcome in TALLIED) tally(ctx, key, made)
                else write(ctx, made, admission = outcome in ADMISSIONS)
            })
            return try {
                await(task, minOf(endBy, SystemClock.uptimeMillis() + WAIT_MS))
            } catch (_: TimeoutException) {
                if (outcome in ADMISSIONS) expired()
                false
            }
        }

        // it was let through, and has done nothing. waits for nothing: there is no time left.
        fun expired() {
            val made = compose(EXPIRED, null)
            writer.execute { write(ctx, made) }
        }

        // the same for a refusal, by what is wrong.
        fun refused(e: RuntimeException) {
            if (e is Blocklist.Refused) e.about?.let { target = it }
            log(when {
                e !is Blocklist.Refused -> INVALID
                e.message == Blocklist.ERROR -> BLOCKED
                e.message == Blocklist.BUSY_ERROR -> NOT_ASKED
                else -> REFUSED
            })
        }

        private fun compose(outcome: String, scope: Permissions.Scope?): AuditChain.Entry = entry(
            COMMAND, "request" to request, "client" to client.id, "label" to label(client.label), "via" to via,
            "cmd" to cmd, "class" to cls, "target" to target?.let { app(it) }, "outcome" to outcome,
            "scope" to scope?.name?.lowercase(),
        )
    }

    // a token was refused because of its end, or because the clock is wrong. the client can go on
    // trying, and over intents at any rate, so repeats are always counted, even if there are
    // TALLIES_MAX already: another client could see to that. there are few of these, since nothing
    // in the key is up to a client: its id, the surface, and why. does not wait: it is a refusal.
    fun tokenRefused(ctx: Context, client: TokenStore.Record, surface: Surface) {
        val via = surface.name.lowercase()
        val why = if (client.expired(System.currentTimeMillis())) "expired" else "clock"
        val made = entry(
            TOKEN_EXPIRED, "client" to client.id, "label" to label(client.label), "via" to via, "why" to why,
            "expires" to client.expires,
        )
        writer.execute { tally(ctx, "${client.id} $via $TOKEN_EXPIRED $why", made, TOKEN_TALLY_MS, always = true) }
    }

    // how often the same thing was turned down, or was status, since it was last written.
    private class Tally(val first: AuditChain.Entry) {
        var more = 0L
        var last = 0L
    }

    // write what lets nothing through, but the same only once in forMs. what
    // comes meanwhile is counted, and written as one entry when that time is over. a client that
    // keeps asking could otherwise push the rest out of the log within an hour. what is counted
    // and not yet written is gone if the app ends. always: also beyond TALLIES_MAX, so only for
    // keys that a client cannot make up. runs on the writer.
    private fun tally(
        ctx: Context, key: String, entry: AuditChain.Entry, forMs: Long = TALLY_MS, always: Boolean = false,
    ): Boolean {
        val known = tallies[key]
        if (known != null) {
            known.more++
            known.last = entry.at
            return true
        }
        if (always || tallies.size < TALLIES_MAX) {
            tallies[key] = Tally(entry)
            writer.schedule(Runnable { endTally(ctx, key) }, forMs, TimeUnit.MILLISECONDS)
        }
        return write(ctx, entry)
    }

    private fun endTally(ctx: Context, key: String) {
        val tally = tallies.remove(key) ?: return
        if (tally.more == 0L) return
        write(ctx, AuditChain.Entry(
            "${tally.first.kind}_repeated", System.currentTimeMillis(),
            tally.first.fields + listOf<Pair<String, Any>>("more" to tally.more, "since" to tally.first.at, "last" to tally.last),
        ))
    }

    // add an entry without waiting: on any thread, also with Access's lock.
    fun post(ctx: Context, kind: String, vararg fields: Pair<String, Any?>) {
        val entry = entry(kind, *fields)
        writer.execute { write(ctx, entry) }
    }

    // wait until what was posted so far is on disk, or lost, however long that takes. never do
    // that where a change is saved: the next one, which may be a revocation, would wait too.
    fun awaitIdle() = onWriter { }

    // a difference between two states of Storage, or a switch of AppState. it is saved in the
    // same file as what it is about, and in the same write, with an id, until it is known to be in
    // the log: that is the journal of each of the two. so no save has to wait for the log, and if
    // the app dies before the entry is there, the next start finds the change (see recover).
    class Change internal constructor(
        val id: String, val kind: String, val at: Long, val fields: List<Pair<String, Any>>,
    ) {
        // it is in the log, or never came into force. there is no need to keep it then.
        @Volatile var done = false

        // the log has its entry, or says that it is from before it was cleared. used only on the
        // writer. not the same as done: what never came into force is not in the log.
        internal var logged = false

        // how to find its entry in the files.
        internal val mark = "\"change\":\"$id\""

        // how the first entry of a new log names it, if it is from before the old one was cleared,
        // and that of a new segment, as its own entry may be dropped (see kept). nothing that a
        // client picks can pass for that: a label has no colon in it.
        internal val retired = "change:$id"

        internal fun entry() = AuditChain.Entry(kind, at, listOf<Pair<String, Any>>("change" to id) + fields)

        internal fun recovered() = AuditChain.Entry(
            kind, System.currentTimeMillis(),
            listOf<Pair<String, Any>>("change" to id, "recovered" to true, "made_at" to at) + fields,
        )
    }

    // a change of one switch, for AppState only.
    internal fun change(kind: String, vararg fields: Pair<String, Any>) =
        Change(randomId(), kind, System.currentTimeMillis(), fields.toList())

    // what is different, in the order in which it is to be logged.
    fun changes(before: Storage.State, after: Storage.State): List<Change> {
        val out = ArrayList<Change>()
        val add = { kind: String, fields: List<Pair<String, Any>> ->
            out.add(Change(randomId(), kind, System.currentTimeMillis(), fields))
            Unit
        }
        val old = before.clients.associateBy { it.id }
        val new = after.clients.associateBy { it.id }
        for ((id, c) in new) {
            val was = old[id]
            val who = listOf<Pair<String, Any>>("client" to id, "label" to label(c.label))
            if (was == null) add("client_added", who + listOf("made_by" to c.kind, "mode" to c.mode, "expires" to c.expires))
            else if (was.mode != c.mode) add("mode_changed", who + listOf("mode" to c.mode))
            // it ends early only if the clock was set back (see TokenStore.beginTrustClock). one that had
            // expired by then keeps its time, but is over for good now, which is a change too.
            if (was != null && (was.expires != c.expires || was.ended != c.ended))
                add(if (c.expired(System.currentTimeMillis())) "token_ended" else "token_renewed",
                    who + listOf("expires" to c.expires, "before" to was.expires))
            val rules = after.rules[id].orEmpty()
            val oldRules = before.rules[id].orEmpty()
            for (r in oldRules - rules.toSet()) add("rule_removed", who + about(r))
            for (r in rules - oldRules.toSet()) add("rule_added", who + about(r))
        }
        // its rules go with it.
        for ((id, c) in old) if (id !in new)
            add("client_revoked", listOf("client" to id, "label" to label(c.label), "rules_removed" to before.rules[id].orEmpty().size))
        val was = Blocklist.all(before.blocks)
        val now = Blocklist.all(after.blocks)
        for (pkg in now - was) add("app_blocked", listOf("target" to app(pkg)))
        for (pkg in was - now) add("app_unblocked", listOf("target" to app(pkg)))
        return out
    }

    // clients from a version of the app that knew no end were given one (see TokenStore.decode).
    fun dated(clients: List<TokenStore.Record>): List<Change> = clients.map { c ->
        Change(randomId(), "token_dated", System.currentTimeMillis(),
            listOf("client" to c.id, "label" to label(c.label), "expires" to c.expires))
    }

    private fun about(r: Permissions.Rule): List<Pair<String, Any>> =
        listOf("class" to r.cls, "target" to app(r.target), "answer" to if (r.allow) "allow" else "deny")

    // add changes without waiting. call as they come into force, with Access's lock, so that the
    // entries are in the order in which the changes counted.
    fun changed(ctx: Context, changes: List<Change>) {
        for (c in changes) writer.execute {
            tried.add(c)
            if (write(ctx, c.entry(), change = c)) account(c)
        }
    }

    // changes that were saved, but never came into force. they are not logged, but the journal has
    // them, so clear has to know of them. does not wait.
    fun overruled(changes: List<Change>) = writer.execute { tried.addAll(changes) }

    // all that was in a journal when it was read. some may be missing in the log, since the app
    // died before they got there: those are added now. does not wait. those that the log has, or
    // has had, and those from before it was cleared, are left out: see lookUp. if the log cannot
    // be read or written, this is tried again before each later entry (see settle), and until it
    // has worked they stay in the journal, for the next start. call it before anything that goes
    // by the journal having been read, and also if there is nothing in it.
    fun recover(ctx: Context, from: Journal, changes: List<Change>) = writer.execute {
        tried.addAll(changes)
        unchecked.addAll(changes)
        pending.addAll(changes)
        unread.remove(from)
        settle(ctx)
        tell()
    }

    // these are in no journal any more, also after a power loss, and never will be again. does not
    // wait. call it also if there are none: whatever was in that journal has been replaced.
    fun forgotten(from: Journal, changes: List<Change>) = writer.execute {
        tried.removeAll(changes.toSet())
        unread.remove(from)
    }

    // it is in the log, or named there. on the writer.
    private fun account(c: Change) {
        c.logged = true
        c.done = true
    }

    // go on with what recover has begun. false if some of it is still left: then the log may lack
    // a change that is in force, so commands are refused, and the user is told (see write). what is
    // known to be missing, and could not be added, is counted as lost, though it may still come:
    // once, however often this fails, and however often the app starts. on the writer.
    private fun settle(ctx: Context): Boolean {
        if (pending.isNotEmpty()) try {
            lookUp(ctx)
            for (c in pending.toList()) {
                if (!c.logged) {
                    chainOf(ctx).append(listOf(c.recovered()))
                    AuditChanges.changed()
                }
                account(c)
                pending.remove(c)
            }
        } catch (_: Exception) {
            for (c in pending) if (c !in unchecked && !c.logged) missed(ctx, c, System.currentTimeMillis(), fresh = false)
        }
        unsettled = pending.isNotEmpty()
        return !unsettled
    }

    // the entry of a change could not be written. fresh: it was made just now. on the writer.
    private fun missed(ctx: Context, c: Change, at: Long, fresh: Boolean) = chainOf(ctx).missedChange(c.id, at, fresh) {
        if (unread.isEmpty()) tried.filter { !it.logged }.map { it.id }.toSet() else null
    }

    // find out which of the unchecked changes are accounted for: the log has the entry, or names
    // the change, as it was cleared or its entry was dropped since. on the writer. throws if the
    // log cannot be read: then they stay unchecked. the rest is missing, and stays in `pending` if
    // it is to be added, whoever called this.
    private fun lookUp(ctx: Context) {
        if (unchecked.isEmpty()) return
        val there = chainOf(ctx).found(unchecked.flatMap { listOf(it.mark, it.retired) })
        for (c in unchecked) if (c.mark in there || c.retired in there) account(c)
        unchecked.clear()
    }

    // for the chain, before it drops anything to make room: what the next start has to find in the
    // log, however old it is, or it would add it again. null while a journal has not been read.
    // that lasts only for a moment at the start, or while the clients cannot be read: none is
    // let in then, so none can make the log grow. on the writer. throws if the log cannot be read.
    private fun kept(ctx: Context): List<String>? {
        lookUp(ctx)
        return if (unread.isEmpty()) tried.filter { it.logged }.map { it.retired } else null
    }

    // the switches as they are when the app starts. they are saved in the background, so a crash
    // right after a change can undo it, though it may be in the log by then: this shows it. one
    // that cannot be read must not keep the clients from being loaded.
    fun started(ctx: Context, clients: Int) {
        val switches = try {
            arrayOf<Pair<String, Any?>>(
                "intents" to AppState.intents(ctx), "http" to AppState.http(ctx), "mcp" to AppState.mcp(ctx),
                "require_approval" to AppState.requireApproval(ctx), "address" to AppState.bindAddress(ctx),
            )
        } catch (_: RuntimeException) {
            arrayOf<Pair<String, Any?>>("switches" to "unreadable")
        }
        post(ctx, "app_started", "clients" to clients, *switches)
    }

    // changes as they are saved, for Storage and AppState only. decode throws if they are damaged.
    internal fun encode(changes: List<Change>): JSONArray {
        val arr = JSONArray()
        for (c in changes) {
            val fields = JSONObject()
            for ((key, value) in c.fields) fields.put(key, value)
            arr.put(JSONObject().put("id", c.id).put("k", c.kind).put("t", c.at).put("f", fields))
        }
        return arr
    }

    internal fun decode(arr: JSONArray): List<Change> = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        val f = o.getJSONObject("f")
        Change(o.getString("id"), o.getString("k"), o.getLong("t"),
            f.keys().asSequence().toList().mapNotNull { key -> f.opt(key)?.let { key to it } })
    }

    // the rest is for the ui only, off the main thread. they throw if the files cannot be read
    // or written.

    // check the whole log, and get its last entries, with what can be recovered by now.
    fun view(ctx: Context, max: Int): AuditChain.View = onWriter {
        settle(ctx)
        tell()
        chainOf(ctx).view(max)
    }

    // all of the log as it is in the files, damaged or not. that it was taken is in it. it is a
    // copy, so whoever writes it somewhere does not hold up the log. what was dropped is not in it.
    // if the log is so damaged that this cannot be told, it says so before anything else.
    fun export(ctx: Context): ByteArray {
        post(ctx, "log_exported")
        val copy = ByteArrayOutputStream()
        val view = onWriter { chainOf(ctx).view(0, copy) }
        val log = copy.toByteArray()
        return if (view.bounded) log else UNBOUNDED.toByteArray(Charsets.UTF_8) + log
    }

    // delete all entries, and begin a new log, which says so. the journals may still have changes
    // that are in the old log, or should have been, and the next start would put them into the new
    // one. so the new log has their ids in its first entry, that is, from the moment on that it
    // counts, and then they are taken out of the journals too. if any of that fails, this throws,
    // and can be done again: the ids are kept until it has worked (see forgotten and kept).
    //
    // the app may still be starting, so the writer gets this only after all that the journals
    // had: see Storage.afterRecovery. it must know of all of it before it writes the first entry.
    fun clear(ctx: Context) {
        val (clearing, complete) = Storage.afterRecovery(ctx) {
            writer.submit(Callable<Unit> {
                tallies.clear()
                try {
                    chainOf(ctx).clear(tried.map { it.retired }, allRetired = unread.isEmpty())
                } catch (e: Exception) {
                    unchecked.addAll(tried)  // the new log may count all the same
                    throw e
                } finally {
                    AuditChanges.changed()
                }
                for (c in tried) account(c)
                unchecked.clear()
                pending.clear()
                unwritten = false
                unsettled = false
                tell()
            })
        }
        await(clearing, Defaults.NO_DEADLINE)
        val gone = Storage.forgetLogged(ctx)
        if (!complete || !gone) throw IOException("a journal still has old changes")
    }

    // a field that is null is left out.
    private fun entry(kind: String, vararg fields: Pair<String, Any?>) = AuditChain.Entry(
        kind, System.currentTimeMillis(), fields.mapNotNull { (key, value) -> value?.let { key to it } },
    )

    // on the writer. what is left to recover comes first. if that fails, other entries are still
    // tried, but no command is let through. admission: a command runs only if this returns true.
    // change: what the entry is about, if a journal has that.
    private fun write(ctx: Context, entry: AuditChain.Entry, admission: Boolean = false, change: Change? = null): Boolean {
        val log = chainOf(ctx)
        val settled = settle(ctx)
        try {
            if (admission && !settled) throw IOException("a change may be missing in the log")
            log.append(listOf(entry))
            unwritten = false
            return true
        } catch (_: Exception) {
            if (change != null) missed(ctx, change, entry.at, fresh = true)
            else log.missed(admission, entry.at)
            unwritten = true
            return false
        } finally {
            tell()
            AuditChanges.changed()
        }
    }

    // tell the user, once, that commands are refused. when the app starts, the service that can do
    // that may not be there yet: then the next entry does it. on the writer.
    private fun tell() {
        failing = unwritten || unsettled
        val service = MimicService.instance
        if (!failing) {
            told = false
        } else if (!told && service != null) {
            service.tellAuditProblem()
            told = true
        }
    }

    private fun chainOf(ctx: Context): AuditChain =
        chain ?: AuditChain(File(ctx.applicationContext.filesDir, DIR), keep = { kept(ctx) }).also { chain = it }

    private fun <T> onWriter(block: () -> T): T {
        Storage.requireWorker()
        return await(writer.submit(Callable { block() }), Defaults.NO_DEADLINE)
    }

    // an interrupt means that the request was revoked. it is passed on, but the entry is still
    // waited for: whether it was written has to be known. throws TimeoutException if that is not
    // so by then (SystemClock.uptimeMillis).
    private fun <T> await(task: Future<T>, by: Long): T {
        var interrupted = false
        try {
            while (true) {
                try {
                    return task.get(maxOf(0L, by - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun randomId(): String =
        ByteArray(ID_BYTES).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    // a client picks its own label, so it is cut to what cannot pass for anything else.
    private fun label(text: String): String =
        text.take(LABEL_MAX).map { if (it.isLetterOrDigit() || it in " ._-@") it else '?' }.joinToString("")

    // it can come from a client's arguments, so only what looks like a package gets in.
    private fun app(target: String): String =
        if (target in OTHER_TARGETS || (target.length <= TARGET_MAX && Blocklist.isPackage(target))) target else "(invalid)"
}
