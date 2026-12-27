package com.khimaros.mimic

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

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

    private const val B64 = Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING

    private val rng = SecureRandom()

    // every client id loaded, or given out, since the app started, also for clients that are
    // revoked, not in force yet, or never were. used only with Access's lock.
    private val issued = HashSet<String>()

    // one record per issued token. `token` is the secret; `id` is a non-secret handle used
    // to display and revoke it, and to key its grants. ids are opaque: ones saved by an
    // earlier version are shorter, and stay valid. `mode` is the authorization default when
    // no specific grant matches (see Permissions).
    data class Record(
        val token: String,
        val id: String,
        val label: String,
        val kind: String,
        val created: Long,
        val mode: String,
    )

    private data class Pairing(val code: String, val expiresAt: Long, var attempts: Int)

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
    // redeeming the code mints one. replaces any code already pending.
    fun startPairing(ctx: Context, nowMs: Long): String = Access.exclusive {
        close(ctx, "replaced")
        val code = "%06d".format(rng.nextInt(1_000_000))
        val opened = Pairing(code, nowMs + Defaults.PAIRING_WINDOW_MS, Defaults.CODE_ATTEMPTS)
        pending = opened
        AuditLog.post(ctx, "pairing_opened")
        // only so that its end is on record in time: redeemNow looks at the clock itself.
        Handler(Looper.getMainLooper()).postDelayed(
            { Access.exclusive { if (pending === opened) close(ctx, "expired") } }, Defaults.PAIRING_WINDOW_MS + 1,
        )
        code
    }

    // end the pairing window, if one is open, and put on record why. call with the lock held.
    private fun close(ctx: Context, why: String) {
        if (pending == null) return
        pending = null
        AuditLog.post(ctx, "pairing_closed", "why" to why)
    }

    // redeem a one-time code for a fresh per-client token. valid only inside an
    // open window; consumed on success. null on a closed window, or a bad,
    // expired, or attempt-exhausted code. throws Access.Revoked, with nothing changed
    // (no attempt used, code still good, no token), if the request was revoked. it also
    // throws that if "revoke all" cancelled the new client while it was being saved: the
    // code is used up then, but there is no token.
    fun redeem(permit: Access.Permit, ctx: Context, code: String, nowMs: Long, label: String?): Record? {
        Storage.requireWorker()
        Storage.load(ctx)  // nothing may read the disk within the commit
        val minted = permit.commit { redeemNow(ctx, code, nowMs, label) } ?: return null
        return saved(ctx, minted) ?: throw Access.Revoked()
    }

    private fun redeemNow(ctx: Context, code: String, nowMs: Long, label: String?): Minted? {
        val p = pending ?: return null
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
    // "revoke all" cancelled it while it was being saved.
    fun mintLegacy(ctx: Context, label: String?): Record? {
        Storage.requireWorker()
        return beginMintLegacy(ctx, label)()
    }

    // draw makes up an id; only the device tests bring their own.
    internal fun beginMintLegacy(ctx: Context, label: String?, draw: () -> String = { randomId() }): () -> Record? {
        val minted = Access.exclusive { mint(ctx, Defaults.KIND_LEGACY, label, draw) }
        return { saved(ctx, minted) }
    }

    // a new token is given out, and works, only once it is saved. null if "revoke all" came
    // meanwhile: the token never worked, so nobody may get to see it.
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
        found
    }

    // forget every token and grant, and close any open window.
    fun clear(ctx: Context) {
        Storage.requireWorker()
        beginClear(ctx)()
    }

    internal fun beginClear(ctx: Context): () -> Unit {
        Access.revoking {
            // the blocklist stays: it is not about clients.
            Storage.take(ctx, { true }) { it.copy(clients = emptyList(), rules = emptyMap()) }
            close(ctx, "cancelled")
        }
        return { Storage.save(ctx) }
    }

    // constant-time match against every stored token (no early exit reveals which
    // one matched). returns the matching record (for authorization), or null.
    fun find(ctx: Context, candidate: String?): Record? {
        if (candidate.isNullOrEmpty()) return null
        val cand = candidate.toByteArray(Charsets.UTF_8)
        var match: Record? = null
        for (r in list(ctx)) {
            if (MessageDigest.isEqual(r.token.toByteArray(Charsets.UTF_8), cand)) match = r
        }
        return match
    }

    fun verify(ctx: Context, candidate: String?): Boolean = find(ctx, candidate) != null

    // the record as it is now (its mode may have changed), or null once revoked.
    fun current(ctx: Context, record: Record): Record? =
        list(ctx).firstOrNull { it.id == record.id && it.token == record.token }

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

    // call with the lock held.
    private fun mint(ctx: Context, kind: String, label: String?, draw: () -> String = { randomId() }): Minted {
        val token = Base64.encodeToString(ByteArray(Defaults.TOKEN_BYTES).also { rng.nextBytes(it) }, B64)
        val id = freshId(ctx, draw)
        // every token defaults to ask; set a token to allow-all in the ui for a
        // headless client that cannot answer a prompt.
        val rec = Record(token, id, label?.trim()?.ifEmpty { null } ?: "client", kind, System.currentTimeMillis(), Defaults.MODE_ASK)
        // not tried again if it fails: nobody is waiting for the token any more.
        val text = { ui: Context -> ui.getString(R.string.not_saved_client, rec.label) }
        // freshId knows only the clients loaded by now. if the saved ones could not be read,
        // they may be recovered before this is saved, and one of them may have the id.
        val fits = { s: Storage.State -> s.clients.none { it.id == id } }
        val offer = Storage.Offer(id, SUBJECT_CLIENT, again = false, text, fits) { it.copy(clients = it.clients + rec) }
        return Minted(rec, Storage.offer(offer))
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

    // the clients as they are saved, for Storage only. decode throws if they are damaged.
    internal fun decode(arr: JSONArray): List<Record> = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        Record(
            o.getString("t"),
            o.getString("id"),
            o.optString("label", "client"),
            o.optString("kind", Defaults.KIND_PAIRED),
            o.optLong("created", 0),
            o.optString("mode", Defaults.MODE_ASK),
        )
    }

    internal fun encode(records: List<Record>): JSONArray {
        val arr = JSONArray()
        for (r in records) {
            arr.put(
                JSONObject().put("t", r.token).put("id", r.id).put("label", r.label)
                    .put("kind", r.kind).put("created", r.created).put("mode", r.mode)
            )
        }
        return arr
    }

    private fun randomId(): String =
        ByteArray(Defaults.TOKEN_ID_BYTES).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun constantEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
