package com.khimaros.mimic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

// per-token authorization rules, by token id. a rule grants or denies one action class
// against one target app, or all apps ("*"). resolution prefers an exact (class, app)
// rule over a (class, *) wildcard; with no rule, the token's mode decides (allow_all ->
// allow, ask -> prompt). minting and revoking rules are gui/prompt driven, never remote.
// Storage has the rules in force, and saves them together with the clients: a client's
// rules go with the client.
object Permissions {
    const val TARGET_ANY = "*"

    private const val ID_BYTES = 16

    private val rng = SecureRandom()

    // every rule id given out since the app started, also for rules that are not in force
    // yet or never were: an offer still goes by its id. used only with Access's lock.
    private val issued = HashSet<String>()

    enum class Decision { ALLOW, DENY, ASK }

    // The prompt can approve one request or a short live session.
    enum class Scope { ONCE, SESSION }

    data class Rule(val id: String, val cls: String, val target: String, val allow: Boolean) {
        // what the rule is about: a client has at most one rule for each.
        internal val subject get() = "$cls $target"

        // whether this answer, given now, cancels an earlier offer about that subject which
        // is not in force yet. a denial for all apps cancels those for single apps too:
        // once in force, an approval for one app would outrank it.
        internal fun overrules(earlier: String): Boolean =
            earlier == subject || (!allow && target == TARGET_ANY && earlier.startsWith("$cls "))
    }

    // an answer to remember, not yet saved. a denial is already in force.
    class Answer internal constructor(internal val approval: Storage.Offer?)

    fun rules(ctx: Context, tokenId: String): List<Rule> = Storage.state(ctx).rules[tokenId] ?: emptyList()

    // resolve a decision for (token, class, target): most specific rule wins, else
    // the token mode.
    fun decision(ctx: Context, tokenId: String, mode: String, cls: String, target: String): Decision {
        val rules = rules(ctx, tokenId)
        val exact = rules.firstOrNull { it.cls == cls && it.target == target }
        val wild = rules.firstOrNull { it.cls == cls && it.target == TARGET_ANY }
        val rule = exact ?: wild
        return when {
            rule != null -> if (rule.allow) Decision.ALLOW else Decision.DENY
            mode == Defaults.MODE_ALLOW_ALL -> Decision.ALLOW
            else -> Decision.ASK
        }
    }

    // remember an answer, replacing any rule for the same (class, target). a denial is
    // in force at once, and cancels the approvals it covers that are still being saved, or
    // could not be. an approval is in force only once it is saved. call only in a commit of the
    // client's permit, so that no revoked client gets one, and then saveAnswer without
    // the lock. stands: see Storage.Offer. an approval is saved after its command has run, or
    // later still if that failed, so it has to say until when the request had a right to it
    // (Access.Permit.approvalStanding). a denial needs none. draw makes up an id; only the device tests
    // bring their own.
    fun remember(
        ctx: Context, tokenId: String, cls: String, target: String, allow: Boolean, stands: () -> Boolean,
        draw: () -> String = { randomId() },
    ): Answer {
        val rule = Rule(freshId(ctx, draw), cls, target, allow)
        val change = { s: Storage.State -> edit(s, tokenId) { rules -> rules.filterNot { it.subject == rule.subject } + rule } }
        if (allow) return Answer(offer(tokenId, rule, R.string.not_saved_allow, stands, change))
        Storage.take(ctx, { it.client == tokenId && rule.overrules(it.subject) }, change)
        return Answer(null)
    }

    // save a remembered answer. the client is not told if that fails, but the user is. a
    // denial is then in force until the app restarts, and an approval never was, so the
    // user is asked again. an approval that is in force, but might not survive a power
    // loss, is no failure: Storage.give warns of that itself.
    fun saveAnswer(ctx: Context, answer: Answer) {
        try {
            if (answer.approval != null) Storage.give(ctx, answer.approval) else Storage.save(ctx)
        } catch (_: Storage.NotSaved) {
            MimicService.instance?.tellNotSaved()
        }
    }

    // instead of saveAnswer, for an approval whose command did nothing for lack of time, or whose
    // request was revoked, or ran out, meanwhile: it is not in force yet, and now never will be. a
    // denial is, and stays.
    fun withdraw(answer: Answer) {
        answer.approval?.let { Storage.withdraw(it) }
    }

    // Stop withdraws positive authority and preserves all denials.
    internal fun beginStop(ctx: Context, id: String): () -> Unit {
        Storage.take(ctx, { it.client == id }) { s ->
            edit(s.copy(clients = s.clients.map {
                if (it.id == id) it.copy(mode = Defaults.MODE_ASK) else it
            }), id) { rules -> rules.filterNot { it.allow } }
        }
        return { Storage.save(ctx) }
    }

    // gui-only: drop one rule. call off the main thread; throws Storage.NotSaved. dropping
    // a denial can give access, so the denial stays in force until that is saved. it saves
    // even if there is no such rule, as TokenStore.revoke does.
    fun revoke(ctx: Context, tokenId: String, ruleId: String): Boolean {
        Storage.requireWorker()
        return beginRevoke(ctx, tokenId, ruleId)()
    }

    // the part of revoke that is in memory, on any thread: an approval is gone at once.
    // returns the rest, which saves it: see TokenStore.beginRevoke. it drops the very rule
    // that it looked at to tell an approval from a denial, and no other, whatever its id.
    internal fun beginRevoke(ctx: Context, tokenId: String, ruleId: String): () -> Boolean {
        val rule = rules(ctx, tokenId).firstOrNull { it.id == ruleId }
        val change = { s: Storage.State -> edit(s, tokenId) { rules -> rules.filterNot { it == rule } } }
        if (rule != null && !rule.allow) {
            // the user does that in the ui, so it hangs on no request.
            val undeny = offer(tokenId, rule, R.string.not_saved_undeny, { true }, change)
            return { Storage.give(ctx, undeny); true }
        }
        Access.exclusive {
            Storage.take(ctx, { it.client == tokenId && it.subject == rule?.subject }, change)
        }
        return { Storage.save(ctx); rule != null }
    }

    private fun offer(
        tokenId: String, rule: Rule, text: Int, stands: () -> Boolean, change: (Storage.State) -> Storage.State,
    ) = Storage.offer(Storage.Offer(
        tokenId, rule.subject, again = true,
        text = { it.getString(text, tokenId, rule.cls, if (rule.target == TARGET_ANY) "any app" else rule.target) },
        stands = stands,
        change = change,
    ))

    // change the rules of a client, if it is still there.
    private fun edit(s: Storage.State, tokenId: String, change: (List<Rule>) -> List<Rule>): Storage.State {
        if (s.clients.none { it.id == tokenId }) return s
        val rules = change(s.rules[tokenId] ?: emptyList())
        return s.copy(rules = if (rules.isEmpty()) s.rules - tokenId else s.rules + (tokenId to rules))
    }

    // the rules of one client as they are saved, for Storage only. decode throws if they are
    // damaged: without a denial, the client could do more.
    internal fun decode(arr: JSONArray): List<Rule> = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        Rule(o.getString("id"), o.getString("cls"), o.getString("target"), o.getBoolean("allow"))
    }

    // throws if it is not clear which rule is meant, or which one counts: two with the same
    // id, or two of one client about the same thing. remember makes neither, so the saved
    // rules are damaged then, and Storage lets nobody in.
    internal fun requireDistinct(rules: Map<String, List<Rule>>) {
        val ids = rules.values.flatten().map { it.id }
        check(ids.toSet().size == ids.size) { "two rules with the same id" }
        for (list in rules.values) {
            check(list.map { it.subject }.toSet().size == list.size) { "two rules about the same thing" }
        }
    }

    internal fun encode(rules: List<Rule>): JSONArray {
        val arr = JSONArray()
        for (r in rules) {
            arr.put(JSONObject().put("id", r.id).put("cls", r.cls).put("target", r.target).put("allow", r.allow))
        }
        return arr
    }

    // an id that no rule of any client has, or had since the app started. random ids this
    // long do not collide, but revoking goes by them, so that is not left to chance.
    private fun freshId(ctx: Context, draw: () -> String): String {
        check(Access.held()) { "a new rule needs the access lock" }
        val inForce = Storage.state(ctx).rules.values.flatten().map { it.id }
        var id: String
        do {
            id = draw()
        } while (id in inForce || id in issued)
        issued.add(id)
        return id
    }

    private fun randomId(): String =
        ByteArray(ID_BYTES).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
}
