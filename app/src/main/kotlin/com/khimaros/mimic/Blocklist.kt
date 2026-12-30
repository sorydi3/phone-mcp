package com.khimaros.mimic

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

// apps no client can ever launch, read, or act on, whatever its mode and grants, and also
// with approval turned off. checked when a command is admitted (Commands.runGuarded), and
// again right before each act or read, against what is on screen then (MimicService).
//
// what is saved, with the clients (see Storage), is only how the user's list differs from
// SEED, so apps seeded by a later version are blocked too. it is changed only in the ui: no
// command does, and mimic refuses input to its own screen, so no client can tap there.
object Blocklist {
    // all a client hears: not which app, nor whether it is installed.
    const val ERROR = "blocked"
    const val PAUSED_ERROR = "paused or approval expired"
    const val VERIFY_ERROR = "cannot verify target"
    const val CHANGED_ERROR = "Control changed since approval"
    const val PASSWORD_ERROR = "refused: password field"
    const val OWN_ERROR = "refused: only the user can operate Phone MCP's own screen"
    const val CLEARANCE_ERROR = "could not confirm the approval screen closed; try again"
    const val UNKNOWN_ERROR = "cannot tell which apps are on screen; try again"
    // these name no app either: which one it is now is not for the client to know.
    const val FRONT_ERROR = "refused: the app in front changed; look at the screen again"
    const val OTHER_ERROR = "refused: that part of the screen belongs to another app"
    const val GONE_ERROR = "refused: that element is no longer on screen; find it again"
    const val UNSTEADY_ERROR = "refused: the screen kept changing during the screenshot; try again"

    const val MOVING_ERROR = "refused: the windows on screen kept changing; try again"
    const val GESTURE_ERROR = "refused: another gesture is still going on; try again"
    const val BUSY_ERROR = "permission_required: the device is busy with another request, so the user was not asked; run this again"

    // a command may not go on. Commands.run makes it a failed result.
    class Refused(message: String) : RuntimeException(message) {
        // the app it is about, if that is not known otherwise. for the audit log only: the
        // client does not get to hear it.
        var about: String? = null
    }

    data class Edits(val added: Set<String> = emptySet(), val removed: Set<String> = emptySet())

    // by package, with a name for the ui. a wrong id protects nothing and looks as if it
    // did. how sure each one is, and that none was looked up in a store yet, is in DESIGN.md
    // (blocked apps). an old id stays when an app gets a new one: it may still be installed.
    val SEED: Map<String, String> = mapOf(
        // authenticators
        "com.google.android.apps.authenticator2" to "Google Authenticator",
        "com.authy.authy" to "Authy",
        "com.azure.authenticator" to "Microsoft Authenticator",
        // password managers
        "com.onepassword.android" to "1Password",
        "com.agilebits.onepassword" to "1Password 7",
        "com.x8bit.bitwarden" to "Bitwarden",
        "com.kunzisoft.keepass.free" to "KeePassDX",
        "com.kunzisoft.keepass.pro" to "KeePassDX Pro",
        "com.kunzisoft.keepass.libre" to "KeePassDX (F-Droid)",
        "keepass2android.keepass2android" to "Keepass2Android",
        "keepass2android.keepass2android_nonet" to "Keepass2Android Offline",
        "com.android.keepass" to "KeePassDroid",
        "com.lastpass.lpandroid" to "LastPass",
        "com.dashlane" to "Dashlane",
        "proton.android.pass" to "Proton Pass",
        // banks and payment
        "es.lacaixa.mobile.android.newwapicon" to "CaixaBankNow",
        "com.imaginbank.app" to "imagin",
        "com.bbva.bbvacontigo" to "BBVA Spain",
        "es.bancosantander.apps" to "Santander Spain",
        "net.inverline.bancosabadell.officelocator.android" to "Banco Sabadell",
        "com.bankinter.launcher" to "Bankinter",
        "www.ingdirect.nativeframe" to "ING Spain",
        "de.ingdiba.bankingapp" to "ING Germany",
        "com.ing.mobile" to "ING Netherlands",
        "com.revolut.revolut" to "Revolut",
        "de.number26.android" to "N26",
        "com.transferwise.android" to "Wise",
        "com.paypal.android.p2pmobile" to "PayPal",
        "es.unicajabanco.app" to "Unicaja",
        "es.univia.unicajamovil" to "Unicaja (old app)",
        "com.kutxabank.android" to "Kutxabank",
        "com.grupocajamar.wefferent" to "Grupo Cajamar",
        "com.rsi.nba" to "Ruralvía",
        "com.rsi" to "Ruralvía (old app)",
        "es.openbank.mobile" to "Openbank",
        "es.evobanco.bancamovil" to "EVO Banco",
    )

    // stands in for the client in a Storage.Offer: no client has an empty id.
    private const val CLIENT = ""
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun isPackage(name: String): Boolean = PACKAGE.matches(name)

    fun blocks(ctx: Context, pkg: String?): Boolean {
        if (pkg == null) return false
        val edits = Storage.state(ctx).blocks
        return pkg in edits.added || (pkg in SEED && pkg !in edits.removed)
    }

    // whether any of these texts, off a screen that opens other apps, has the name of a
    // blocked app in it, as whole words. an app with no launcher entry is not known here.
    fun named(ctx: Context, texts: List<String>): Boolean {
        val pm = ctx.packageManager
        val names = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .filter { blocks(ctx, it.activityInfo.packageName) }
            .map { it.loadLabel(pm).toString().trim() }.filter { it.isNotEmpty() }.distinct()
        return names.any { name ->
            val word = Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(name) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
            texts.any { word.containsMatchIn(it) }
        }
    }

    fun list(ctx: Context): List<String> = all(Storage.state(ctx).blocks).sorted()

    internal fun all(edits: Edits): Set<String> = edits.added + (SEED.keys - edits.removed)

    // gui-only, both in two steps as in TokenStore. blocking takes access away, so it is in
    // force at once.
    internal fun beginAdd(ctx: Context, pkg: String): () -> Unit {
        require(isPackage(pkg)) { "not a package name" }
        Access.exclusive {
            Storage.take(ctx, { it.client == CLIENT && it.subject == pkg }) { s ->
                val added = if (pkg in SEED) s.blocks.added else s.blocks.added + pkg
                s.copy(blocks = Edits(added, s.blocks.removed - pkg))
            }
        }
        return { Storage.save(ctx) }
    }

    // unblocking gives access, so the app stays blocked until that is saved.
    internal fun beginRemove(ctx: Context, pkg: String): () -> Unit {
        val text = { ui: Context -> ui.getString(R.string.not_saved_unblock, pkg) }
        val offer = Storage.offer(Storage.Offer(CLIENT, pkg, again = true, text) { s ->
            val removed = if (pkg in SEED) s.blocks.removed + pkg else s.blocks.removed
            s.copy(blocks = Edits(s.blocks.added - pkg, removed))
        })
        return { Storage.give(ctx, offer) }
    }

    // for Storage only. a file from before there was a blocklist has none: the seed counts
    // then. anything else that is not a list throws, as for damaged clients.
    internal fun decode(all: JSONObject): Edits {
        if (!all.has(KEY)) return Edits()
        val o = all.getJSONObject(KEY)
        return Edits(strings(o.getJSONArray("added")), strings(o.getJSONArray("removed")))
    }

    internal fun encode(edits: Edits): JSONObject =
        JSONObject().put("added", JSONArray(edits.added)).put("removed", JSONArray(edits.removed))

    private fun strings(arr: JSONArray): Set<String> = (0 until arr.length()).map { arr.getString(it) }.toSet()

    internal const val KEY = "blocklist"
}
