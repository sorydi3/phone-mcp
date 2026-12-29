package com.khimaros.mimic

import java.text.Normalizer

internal interface PasswordNodes<N : Any> {
    fun read(node: N): FieldInfo
    fun childList(node: N): List<N>
    fun parent(node: N): N?
    fun label(node: N): N?
}

private val CAMEL = Regex("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
// Camel splitting turns PINs into PI Ns and OTPcode into OT Pcode.
private val ACRONYM = Regex("""(?<!\p{Lu})(?:PIN|OTP)(?:s|codes?)?(?=[A-Z][a-z]|(?!\p{L}))""")
private val PASSWORD_ID = Regex("password|passwd|pwd|contrase[ñn]a", RegexOption.IGNORE_CASE)
private val PASSWORD_WORD = Regex(
    """(?<!\p{L})(?:passwords?|passwd|passphrases?|passcodes?|pass|pwd|(?:pin|otp)(?:code)?s?|contrase[ñn]as?|claves?|""" +
        """senhas?|passwort|mot de passe|verification codes?|security codes?|one time codes?|c[oó]digos?|cvv|cvc)(?!\p{L})""",
    RegexOption.IGNORE_CASE,
)
private val ACTION = Regex("""(?:show|hide|forgot|reset|change) (?:your )?password\??|(?:mostrar|ocultar) contrase[ñn]a|paste|pegar""",
    RegexOption.IGNORE_CASE)

private fun normalize(value: String) = Normalizer.normalize(value.trim(), Normalizer.Form.NFC)

private fun cue(value: String): Boolean {
    if (value.isBlank()) return false
    val normalized = normalize(value)
    if (ACRONYM.containsMatchIn(normalized)) return true
    val words = normalized.replace(CAMEL, " ").replace('_', ' ').replace('-', ' ')
    return PASSWORD_WORD.containsMatchIn(words) || words.trimEnd(':', '*', ' ').equals("code", ignoreCase = true)
}

internal class FieldInfo(
    val text: String = "", val desc: String = "", hint: String = "", id: String = "",
    val field: Boolean = false, val single: Boolean = false, val platformSecret: Boolean = false,
    val clickable: Boolean = false, button: Boolean = false, val page: Boolean = false,
    val keyboard: Boolean = false, val count: Int = 0,
) {
    val action = !field && (button || (clickable && count == 0 &&
        ACTION.matches(normalize(text.ifBlank { desc }))))
    val metadata = cue(id) || (id.isNotEmpty() && PASSWORD_ID.containsMatchIn(normalize(id))) || cue(hint)
    private val description = cue(desc)
    private val content = cue(text) || description
    val label = metadata || content
    val short = maxOf(text.length, desc.length, hint.length) <= 64
    val siblingLabel = short && label
    val meaningful = (text + desc + hint).any { it.isLetterOrDigit() }
    val own = platformSecret || (!keyboard && !action && (
        (field || (!page && count <= 4)) && metadata ||
            (field || (!page && count in 1..4)) && content ||
            (count == 0 && !clickable && !page && description)
        ))

}

// Only the internal launch and paste checks may consume these names.
internal fun guardNames(platformSecret: Boolean, field: Boolean, text: CharSequence?, desc: CharSequence?): List<String> =
    if (platformSecret || field) emptyList()
    else listOfNotNull(text?.toString(), desc?.toString()).filter { it.isNotEmpty() }

// One instance per operation. Node identity is the accessibility window/source pair.
internal class PasswordMask<N : Any>(private val nodes: PasswordNodes<N>) {
    private val info = HashMap<N, FieldInfo>()
    private val children = HashMap<N, List<N>>()
    private val parents = HashMap<N, N>()
    private val decisions = HashMap<N, Boolean>()
    private val neighbors = HashMap<N, Map<N, Boolean>>()
    private fun read(n: N) = info.getOrPut(n) { nodes.read(n) }
    fun rawChildren(n: N) = children.getOrPut(n) {
        nodes.childList(n).also { list -> list.forEach { parents[it] = n } }
    }
    fun protectedField(n: N) = decisions.getOrPut(n) { classify(n) }

    fun standalone(n: N): Boolean =
        generateSequence(n) { nodes.parent(it) }.any { protectedField(it) }

    private fun classify(n: N): Boolean {
        val f = read(n)
        if (f.own) return true
        if (f.keyboard || f.action || (f.page && !f.field)) return false
        if (nodes.label(n)?.let { read(it).label } == true) return true
        if (f.field && rawChildren(n).any { read(it).label }) return true
        if (f.metadata && summary(n).credentialGroup) return true
        val parent = parents[n] ?: nodes.parent(n) ?: return f.field
        val near = neighbors.getOrPut(parent) { index(parent) }[n] ?: return f.field
        if (!near || f.field || f.count <= 4) return near
        return summary(n).credentialGroup
    }

    private class Summary {
        var fields = 0
        var nonSingle = 0
        val credentialGroup get() = fields > 0 && nonSingle <= 1
        var short = true
        var label = false
        var meaningful = false
    }

    // A row with its own input cannot lend its label to the next row.
    private fun summary(n: N, depth: Int = 3): Summary {
        val f = read(n)
        val s = Summary()
        if (f.field || f.platformSecret) {
            s.fields = 1
            if (!f.single) s.nonSingle++
        } else if (f.page || f.action) {
            s.label = f.action && f.siblingLabel
            s.meaningful = f.page
            s.short = false
        } else {
            s.label = f.siblingLabel
            s.short = f.short
            s.meaningful = f.meaningful
            if (depth > 0) for (child in rawChildren(n)) {
                val sub = summary(child, depth - 1)
                s.fields += sub.fields
                s.nonSingle += sub.nonSingle
                s.short = s.short && sub.short
                s.label = s.label || sub.label
                s.meaningful = s.meaningful || sub.meaningful
            }
        }
        return s
    }

    // Two linear passes, even for long runs of separators or split OTP digits.
    private fun index(parent: N): Map<N, Boolean> {
        val siblings = rawChildren(parent)
        val summaries = siblings.map { summary(it) }
        val result = HashSet<N>()
        for (order in listOf(siblings.indices, siblings.indices.reversed())) {
            var adjacent = false
            var fieldsOnly = false
            var canSkipHelper = false
            var nonSingle = 0
            for (i in order) {
                val n = siblings[i]
                val s = summaries[i]
                if (s.fields > 0) {
                    // A split code may have one cell without maxLength.
                    nonSingle += s.nonSingle
                    if (adjacent && (!fieldsOnly || nonSingle <= 1)) result.add(n)
                    adjacent = adjacent && nonSingle <= 1
                    fieldsOnly = true
                    canSkipHelper = false
                    continue
                }
                if (adjacent && !fieldsOnly) result.add(n)
                if (s.label) {
                    adjacent = true
                    fieldsOnly = read(n).clickable && read(n).count > 0
                    canSkipHelper = true
                    nonSingle = 0
                } else if (s.meaningful) {
                    adjacent = adjacent && canSkipHelper && s.short
                    canSkipHelper = false
                    fieldsOnly = true
                }
            }
        }
        return siblings.associateWith { it in result }
    }
}
