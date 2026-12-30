package com.khimaros.mimic

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

// every surface is gated by a secret token, but there is no single shared token:
// each client holds its own, so individual ones can be revoked. they live in an
// app-private file (see Storage), unreadable by other apps without root.
//
// a client obtains a token one of two ways:
//   pairing -- the user taps "start pairing" (opening a short, time-boxed window),
//              the app shows a one-time code, and the client exchanges it (over any
//              surface) for a freshly minted per-client token.
//   legacy  -- the user reveals a long-lived token in the ui and pastes it into a
//              client that cannot pair (mcp config, etc).
// minting outside pairing and all revocation are gui-only (physical access).
//
// no token works forever: each has an end, Defaults.TOKEN_LIFETIME_MS after it was made. from then
// on it is refused like an unknown one, and that is on record. its client stays in the list, with
// its grants, until the user renews it (the same token then works again) or revokes it. none works
// while the device's clock is set back by a day or more (see WallClock).
//
// Storage has the list that is in force, and saves it. each change is made to that list
// under Access's lock, so that two at once cannot undo each other, and is on disk before
// it is reported as done. so call these off the main thread; they throw Storage.NotSaved.
//
// the ui may not wait for the disk to take access away, so it makes a change in two steps.
// a begin function does what is in memory, on any thread and without waiting for a save:
// access is taken away, or an offer is announced. it returns the rest, which saves the
// change, and must then be run off the main thread. changes count in the order they were
// begun, so a revocation also overrules what was asked for before it and is not saved yet.
// Storage must have been loaded before a begin function is called.
object TokenStore {
    // what an offer can be about, besides a rule (see Storage.Offer).
    private const val SUBJECT_CLIENT = "client"
    private const val SUBJECT_MODE = "mode"
    private const val SUBJECT_EXPIRY = "expiry"
    private const val SUBJECT_CLOCK = "clock"

    // only whoever has the token gets to see this.
    private const val EXPIRED_ERROR = "unauthorized: token expired. renew this client on the device, or pair again"
    private const val BAD_TOKEN_ERROR = "unauthorized: bad or missing token"

    private const val B64 = Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING

    private val rng = SecureRandom()

    // every client id loaded, or given out, since the app started, also for clients that are
    // revoked, not in force yet, or never were. used only with Access's lock.
    private val issued = HashSet<String>()

    // one record per issued token. `token` is the secret; `id` is a non-secret handle used
    // to display and revoke it, and to key its grants. ids are opaque: ones saved by an
    // earlier version are shorter, and stay valid. `mode` is the authorization default when
    // no specific grant matches (see Permissions). `expires` is when the token stops working.
    // `ended`: it has stopped for good, whatever the clock says, until the user renews it. a time
    // alone cannot say that: setting the clock back by a minute would undo it (see beginTrustClock).
    data class Record(
        val token: String,
        val id: String,
        val label: String,
        val kind: String,
        val created: Long,
        val mode: String,
        val expires: Long,
        val ended: Boolean,
    ) {
        // no token counts while the clock is behind what it was: setting it back must not make one
        // last. everyone who goes by a token asks this, so there is no way around it. an end that is
        // too far away does not count either (see Defaults.CLOCK_SLACK_MS): that needs no memory of
        // earlier times. nowMs is what the clock says now, and nothing else (see WallClock).
        fun valid(nowMs: Long): Boolean = !WallClock.behind(nowMs) && inTime(nowMs)

        private fun inTime(nowMs: Long): Boolean =
            !expired(nowMs) && expires - nowMs <= Defaults.TOKEN_LIFETIME_MS + Defaults.CLOCK_SLACK_MS

        // false for one that is refused only because of the clock.
        fun expired(nowMs: Long): Boolean = ended || nowMs >= expires
    }

    // when each client's token was last accepted, since the app started. only in memory: saving it
    // would take a write for each request.
    private val used = ConcurrentHashMap<String, Long>()

    private data class Pairing(val era: Int, val code: String, val expiresAt: Long, var attempts: Int, val context: Context)

    // only in memory, on purpose: a restart closes the window.
    @Volatile
    private var pending: Pairing? = null

    // a token being made: not valid, or listed, until it is saved.
    private class Minted(val record: Record, val offer: Storage.Offer)

    fun list(ctx: Context): List<Record> = Storage.state(ctx).clients

    fun isPaired(ctx: Context): Boolean = list(ctx).isNotEmpty()

    fun count(ctx: Context): Int = list(ctx).size

    fun pairingActive(nowMs: Long): Boolean {
        val p = pending ?: return false
        return nowMs <= p.expiresAt && p.attempts > 0
    }

    // milliseconds left on the open pairing window (0 once it is used or expired).
    fun pairingRemainingMs(nowMs: Long): Long {
        val p = pending ?: return 0
        if (p.attempts <= 0) return 0
        return (p.expiresAt - nowMs).coerceAtLeast(0)
    }

    // open a pairing window and return its one-time code. no token is created yet;
    // redeeming the code mints one. replaces any code already pending. null, with nothing changed,
    // while the clock is behind: see beginTrustClock.
    fun startPairing(ctx: Context, nowMs: Long): String? = Access.exclusive {
        val era = WallClock.eraIfRight(nowMs) ?: return@exclusive null
        close(ctx, "replaced")
        val code = "%06d".format(rng.nextInt(1_000_000))
        val opened = Pairing(era, code, nowMs + Defaults.PAIRING_WINDOW_MS, Defaults.CODE_ATTEMPTS, ctx.applicationContext)
        pending = opened
        AuditLog.post(ctx, "pairing_opened")
        // only so that its end is on record in time: redeemNow looks at the clock itself.
        Handler(Looper.getMainLooper()).postDelayed(
            { Access.exclusive { if (pending === opened) close(ctx, "expired") } }, Defaults.PAIRING_WINDOW_MS + 1,
        )
        code
    }

    private var pairingEpoch = Any()

    // A trust transition also cancels a redemption awaiting its final rename.
    internal fun cancelPairing(why: String = "cancelled") {
        check(Access.held())
        pairingEpoch = Any()
        pending?.let { close(it.context, why) }
    }

    // end the pairing window, if one is open, and put on record why. call with the lock held.
    private fun close(ctx: Context, why: String) {
        if (pending == null) return
        pending = null
        AuditLog.post(ctx, "pairing_closed", "why" to why)
    }

    // redeem a one-time code for a fresh per-client token. valid only inside an
    // open window; consumed on success. null on a closed window, or a bad,
    // expired, or attempt-exhausted code, or if the clock is behind: that closes the window
    // and ends no token, since whether the clock is right is not for a client to decide.
    // A revoked request uses no attempt. The transition itself closes the window.
    // A later trust change can still cancel the paired client before rename.
    fun redeem(permit: Access.Permit, ctx: Context, code: String, nowMs: Long, label: String?): Record? {
        Storage.requireWorker()
        Storage.load(ctx)  // nothing may read the disk within the commit
        val minted = permit.commit { redeemNow(ctx, code, nowMs, label) } ?: return null
        return saved(ctx, minted) ?: throw Access.Revoked()
    }

    private fun redeemNow(ctx: Context, code: String, nowMs: Long, label: String?): Minted? {
        val p = pending ?: return null
        if (WallClock.eraIfRight(nowMs) != p.era) return null
        if (nowMs > p.expiresAt) { close(ctx, "expired"); return null }
        if (!constantEquals(code, p.code)) {
            p.attempts -= 1
            AuditLog.post(ctx, "pairing_refused", "attempts_left" to p.attempts)
            if (p.attempts <= 0) close(ctx, "attempts_used_up")
            return null
        }
        close(ctx, "code_used")
        return mint(ctx, Defaults.KIND_PAIRED, label)
    }

    // gui-only: mint a long-lived token to paste into a client that cannot pair. null if
    // "revoke all" cancelled it while it was being saved, or if the clock is behind by then.
    fun mintLegacy(ctx: Context, label: String?): Record? {
        Storage.requireWorker()
        return beginMintLegacy(ctx, label)()
    }

    // draw makes up an id; only the device tests bring their own.
    internal fun beginMintLegacy(ctx: Context, label: String?, draw: () -> String = { randomId() }): () -> Record? {
        val minted = Access.exclusive { mint(ctx, Defaults.KIND_LEGACY, label, draw) } ?: return { null }
        return { saved(ctx, minted) }
    }

    // a new token is given out, and works, only once it is saved. null if "revoke all" came
    // meanwhile, or the clock went wrong: the token never worked, so nobody may get to see it.
    private fun saved(ctx: Context, minted: Minted): Record? {
        if (Storage.give(ctx, minted.offer) == Storage.Given.OVERRULED) return null
        return minted.record
    }

    // gui-only: drop one token by id, together with its grants; that client is rejected,
    // its requests in progress are revoked, and others keep working. it saves even if there
    // is no such client: an earlier try may have dropped it and then failed to save.
    fun revoke(ctx: Context, id: String): Boolean {
        Storage.requireWorker()
        return beginRevoke(ctx, id)()
    }

    internal fun beginRevoke(ctx: Context, id: String): () -> Boolean {
        val found = drop(ctx, id)
        return { Storage.save(ctx); found }
    }

    // the part of revoke that is in memory: in force at once, but not yet saved.
    internal fun drop(ctx: Context, id: String): Boolean = Access.revoking {
        val found = list(ctx).any { it.id == id }
        Storage.take(ctx, { it.client == id }) { s -> s.copy(clients = s.clients.filterNot { it.id == id }, rules = s.rules - id) }
        Sessions.revoked(id)
        found
    }

    // forget every token and grant, and close any open window.
    fun clear(ctx: Context) {
        Storage.requireWorker()
        beginClear(ctx)()
    }

    internal fun beginClear(ctx: Context): () -> Unit {
        Access.revoking {
            Sessions.kill()
            // the blocklist stays: it is not about clients.
            Storage.take(ctx, { true }) { it.copy(clients = emptyList(), rules = emptyMap()) }
        }
        return { Storage.save(ctx) }
    }

    // the record of a token that works now (for authorization), or null.
    fun find(ctx: Context, candidate: String?): Record? {
        val now = System.currentTimeMillis()
        return match(ctx, candidate)?.takeIf { it.valid(now) }?.also { used[it.id] = now }
    }

    // what to tell whoever came with a token that find did not accept. an expired one is put on
    // record here, so that no surface has anything to do with the log. it gives no right to
    // anything, so its record does not leave this function. does not wait for the log.
    fun refusal(ctx: Context, candidate: String?, surface: Surface): String {
        val expired = match(ctx, candidate)?.takeIf { !it.valid(System.currentTimeMillis()) } ?: return BAD_TOKEN_ERROR
        AuditLog.tokenRefused(ctx, expired, surface)
        return EXPIRED_ERROR
    }

    // null if not since the app started.
    fun lastUsed(id: String): Long? = used[id]

    // constant-time match against every stored token (no early exit reveals which
    // one matched), whether it has expired or not.
    private fun match(ctx: Context, candidate: String?): Record? {
        if (candidate.isNullOrEmpty()) return null
        val cand = candidate.toByteArray(Charsets.UTF_8)
        var match: Record? = null
        for (r in list(ctx)) {
            if (MessageDigest.isEqual(r.token.toByteArray(Charsets.UTF_8), cand)) match = r
        }
        return match
    }

    fun verify(ctx: Context, candidate: String?): Boolean = find(ctx, candidate) != null

    // the record as it is now (its mode may have changed), or null once revoked or expired. each
    // commit of a request goes by this (see Access.Permit.forClient), so one that is under way
    // when its token expires starts nothing more, and gets no answer. that end is the one that the
    // record had when the request came in: renewing the token later is for new requests, and does
    // not bring one back that has run out.
    fun current(ctx: Context, record: Record): Record? {
        val now = System.currentTimeMillis()
        if (!record.valid(now)) return null
        return list(ctx).firstOrNull { it.id == record.id && it.token == record.token }?.takeIf { it.valid(now) }
    }

    // whether what a request with that record has begun may still count, to be asked at any later
    // time. it is as current says, and besides only in the era of the clock in which this was called:
    // the record is as old as the request, and does not know if its token has ended and was renewed.
    fun standing(ctx: Context, record: Record): () -> Boolean {
        val era = WallClock.era()
        return { WallClock.isCurrent(era) && current(ctx, record) != null }
    }

    // gui-only: let a client's token work for a whole lifetime from now, also if it has expired or
    // ended. that gives access, so it counts only once it is saved. false if there is no such client,
    // or if the clock is behind, or was by the time that this was to be saved.
    fun renew(ctx: Context, id: String): Boolean {
        Storage.requireWorker()
        return beginRenew(ctx, id)()
    }

    internal fun beginRenew(ctx: Context, id: String): () -> Boolean {
        if (list(ctx).none { it.id == id }) return { false }
        val now = System.currentTimeMillis()
        val era = WallClock.eraIfRight(now) ?: return { false }
        val expires = now + Defaults.TOKEN_LIFETIME_MS
        val text = { ui: Context -> ui.getString(R.string.not_saved_renew, id) }
        val offer = Storage.offer(Storage.Offer(id, SUBJECT_EXPIRY, again = true, text, stands = inEra(era)) { s ->
            s.copy(clients = s.clients.map { if (it.id == id) it.copy(expires = expires, ended = false) else it })
        })
        return { Storage.give(ctx, offer) != Storage.Given.OVERRULED }
    }

    // whether an end that was worked out in that era may still be given. if it could not be saved,
    // that may be tried again much later. by then the user may have said that the clock was wrong at
    // the time, and so ended the very token.
    private fun inEra(era: Int): () -> Boolean = { WallClock.eraIfRight(System.currentTimeMillis()) == era }

    // gui-only: the user says that the clock is right, although it is behind what it was (see
    // WallClock). false if it is not behind, if that is not safe on disk, or if the clients cannot be
    // read: starting over without them is another decision.
    fun trustClock(ctx: Context): Boolean {
        Storage.requireWorker()
        return beginTrustClock(ctx)()
    }

    // nobody knows how much time the tokens have left by that clock, so all of them end, and the user
    // renews each that is to go on. none works at that moment anyway. this has to be what the user
    // was asked, and never a side effect: neither renewing nor adding a client does it, least of all
    // pairing, which a client completes. those are refused until this is done.
    //
    // only once it is safe on disk may the clock count again (see Storage.Offer): or a crash would
    // bring the tokens back with more time than they had. it is not tried again later, since the
    // clock may say something else by then.
    internal fun beginTrustClock(ctx: Context): () -> Boolean {
        if (Storage.problem() in listOf(Storage.Problem.UNREADABLE, Storage.Problem.OLD_FORMAT)) return { false }
        val now = System.currentTimeMillis()
        val era = WallClock.eraIfBehind(now) ?: return { false }
        val text = { ui: Context -> ui.getString(R.string.not_saved_clock) }
        val stands = { WallClock.eraIfBehind(System.currentTimeMillis()) == era }
        val saved = {
            Access.exclusive {
                cancelPairing("clock")
                Access.trustChanged()
                WallClock.accept(era, now)
            }
        }
        val offer = Storage.offer(Storage.Offer(
            "", SUBJECT_CLOCK, again = false, text, stands = stands, saved = saved,
        ) { s ->
            s.copy(clients = s.clients.map { if (it.ended) it else it.copy(expires = minOf(it.expires, now), ended = true) })
        })
        return { Storage.give(ctx, offer) == Storage.Given.SAVED }
    }

    // change a token's authorization mode (gui only). false if there is no such token.
    // ask is in force at once, allow-all only once it is saved.
    fun setMode(ctx: Context, id: String, mode: String): Boolean {
        Storage.requireWorker()
        return beginSetMode(ctx, id, mode)()
    }

    internal fun beginSetMode(ctx: Context, id: String, mode: String): () -> Boolean {
        if (list(ctx).none { it.id == id }) return { false }
        val change = { s: Storage.State ->
            s.copy(clients = s.clients.map { if (it.id == id) it.copy(mode = mode) else it })
        }
        if (mode == Defaults.MODE_ALLOW_ALL) {
            val text = { ui: Context -> ui.getString(R.string.not_saved_mode, id) }
            val offer = Storage.offer(Storage.Offer(id, SUBJECT_MODE, again = true, text, change = change))
            return { Storage.give(ctx, offer); true }
        }
        Access.exclusive { Storage.take(ctx, { it.client == id && it.subject == SUBJECT_MODE }, change) }
        return { Storage.save(ctx); true }
    }

    // call with the lock held. null while the clock is behind: the new token would not work, and
    // must not make the others end.
    private fun mint(ctx: Context, kind: String, label: String?, draw: () -> String = { randomId() }): Minted? {
        val now = System.currentTimeMillis()
        val era = WallClock.eraIfRight(now) ?: return null
        val token = Base64.encodeToString(ByteArray(Defaults.TOKEN_BYTES).also { rng.nextBytes(it) }, B64)
        val id = freshId(ctx, draw)
        // every token defaults to ask; set a token to allow-all in the ui for a
        // headless client that cannot answer a prompt.
        val rec = Record(
            token, id, label?.trim()?.ifEmpty { null } ?: "client", kind, now, Defaults.MODE_ASK,
            expires = now + Defaults.TOKEN_LIFETIME_MS, ended = false,
        )
        // not tried again if it fails: nobody is waiting for the token any more.
        val text = { ui: Context -> ui.getString(R.string.not_saved_client, rec.label) }
        // freshId knows only the clients loaded by now. if the saved ones could not be read,
        // they may be recovered before this is saved, and one of them may have the id.
        val fits = { s: Storage.State -> s.clients.none { it.id == id } }
        val epoch = pairingEpoch
        val current = inEra(era)
        val stands = { current() && (kind != Defaults.KIND_PAIRED || epoch === pairingEpoch) }
        val offer = Storage.Offer(id, SUBJECT_CLIENT, again = false, text, fits, stands) {
            it.copy(clients = it.clients + rec)
        }
        return Minted(rec, if (kind == Defaults.KIND_PAIRED) Storage.enqueue(offer) else Storage.offer(offer))
    }

    // an id that no client has, or had since the app started. random ids this long do not
    // collide, but revoking and grants go by them, so that is not left to chance.
    private fun freshId(ctx: Context, draw: () -> String): String {
        check(Access.held()) { "a new client needs the access lock" }
        val inForce = list(ctx).map { it.id }
        var id: String
        do {
            id = draw()
        } while (id in inForce || id in issued)
        issued.add(id)
        return id
    }

    // for Storage only: the ids of the clients it has loaded are not given out again, even
    // once those are revoked. one may have been given out already, to a client that is not
    // saved yet: that one then fails (see mint).
    internal fun reserve(records: List<Record>) {
        check(Access.held()) { "reserving ids needs the access lock" }
        for (r in records) issued.add(r.id)
    }

    // throws if two clients have the same id: it is not clear then whom a grant or a
    // revocation is for. mint never makes that, so the saved clients are damaged, and
    // Storage lets nobody in.
    internal fun requireDistinct(records: List<Record>) =
        check(records.map { it.id }.toSet().size == records.size) { "two clients with the same id" }

    // the clients as they are saved, for Storage only. decode throws if they are damaged. dated:
    // each has to say when it expires, and whether it has ended. a version of the app that knew no end has not saved any: it
    // is a lifetime from when the token was made, and not from now, so that it comes out the same
    // if the app dies before that is saved. one whose age is not known has long expired.
    internal fun decode(arr: JSONArray, dated: Boolean): List<Record> = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        val created = if (dated) o.getLong("created") else o.optLong("created", 0)
        Record(
            o.getString("t"),
            o.getString("id"),
            o.optString("label", "client"),
            o.optString("kind", Defaults.KIND_PAIRED),
            created,
            o.optString("mode", Defaults.MODE_ASK),
            expires = if (dated) o.getLong("expires") else created + Defaults.TOKEN_LIFETIME_MS,
            ended = dated && o.getBoolean("ended"),
        )
    }

    internal fun encode(records: List<Record>): JSONArray {
        val arr = JSONArray()
        for (r in records) {
            arr.put(
                JSONObject().put("t", r.token).put("id", r.id).put("label", r.label)
                    .put("kind", r.kind).put("created", r.created).put("mode", r.mode).put("expires", r.expires)
                    .put("ended", r.ended)
            )
        }
        return arr
    }

    private fun randomId(): String =
        ByteArray(Defaults.TOKEN_ID_BYTES).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun constantEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
