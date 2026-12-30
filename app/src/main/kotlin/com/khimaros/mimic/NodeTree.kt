package com.khimaros.mimic

import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

private typealias Masks = PasswordMask<AccessibilityNodeInfo>

// a node with no name of its own borrows one from its descendants. bounded so a
// scroll container cannot absorb the whole screen into a single label.
private const val LABEL_MAX_DEPTH = 4
private const val LABEL_MAX_PARTS = 4
private const val LABEL_JOIN = " / "

// how a view request is shaped. parsed once from intent extras so the traversal
// logic stays free of intent plumbing.
data class ViewConfig(
    val format: String,
    val filter: String,
    val maxDepth: Int,
    val pkg: String?,
    // null means the caller did not choose; each format then picks its own default.
    val fields: Set<String>?,
    val by: String?,
    val query: String?,
    val match: String,
) {
    // several filters may be combined ("interactive,visible") and every one must
    // pass, so a caller can narrow to the rows it can actually reach in one dump.
    val filters: List<String> = filter.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    // a json dump carries every attribute unless asked to trim; compact carries
    // the four terse columns. resolved once, not per node.
    val jsonFields: Set<String> = fields ?: NODE_FIELDS.toSet()
    val compactFields: List<String> = (fields ?: COMPACT_FIELDS).filter { it != "children" }

    // Copies for format/filter are made before traversal. Cache invalid patterns too.
    val pattern: Regex? by lazy {
        query?.let { runCatching { Regex(it) }.getOrNull() }
    }

    fun plusFilter(name: String): ViewConfig = copy(filter = "$filter,$name")

    companion object {
        fun from(get: (String) -> String?): ViewConfig = ViewConfig(
            format = get(Extras.FORMAT) ?: Defaults.FORMAT,
            filter = get(Extras.FILTER) ?: Defaults.FILTER,
            maxDepth = get(Extras.MAX_DEPTH)?.toIntOrNull() ?: Defaults.MAX_DEPTH,
            pkg = get(Extras.PACKAGE)?.ifBlank { null },
            fields = get(Extras.FIELDS)
                ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }?.toSet(),
            by = get(Extras.BY)?.ifBlank { null },
            query = get(Extras.QUERY),
            match = get(Extras.MATCH) ?: Defaults.MATCH,
        )
    }
}

// serializes an AccessibilityNodeInfo tree, applying the filter, query, depth,
// and package constraints on the device so the returned payload stays small.
// all traversal is pure with respect to the node tree (read-only).
object NodeTree {

    // DUMP: render the (filtered) tree in the requested format. returns either a
    // json value (tree/flat) or a string (compact).
    fun render(root: AccessibilityNodeInfo?, cfg: ViewConfig): Any =
        renderMatches(root, cfg) ?: when (cfg.format) {
            "compact" -> ""
            "flat" -> JSONArray()
            else -> JSONObject()
        }

    // Only null means a miss. A selected row may serialize to an empty string
    // and a tree may omit the children containing the actual matches.
    fun renderMatches(root: AccessibilityNodeInfo?, cfg: ViewConfig): Any? {
        if (root == null) return null
        val masks = masks(root)
        if (cfg.format != "compact" && cfg.format != "flat") {
            return measured(Stage.TREE) { treeJson(masks, root, cfg, 0) }
        }
        val rows = ArrayList<AccessibilityNodeInfo>()
        measured(Stage.SELECT_ROWS) {
            walk(masks, root, cfg, 0) { rows.add(it); false }
        }
        if (rows.isEmpty()) return null
        return measured(Stage.FORMAT_ROWS) {
            if (cfg.format == "compact") {
                rows.joinToString("\n") { compactLine(masks, it, cfg.compactFields) }
            } else JSONArray().apply {
                rows.forEach { put(nodeJson(masks, it, cfg.jsonFields)) }
            }
        }
    }

    fun firstMatch(root: AccessibilityNodeInfo?, cfg: ViewConfig): AccessibilityNodeInfo? =
        measured(Stage.FIRST_MATCH) {
            root?.let { walk(masks(it), it, cfg, 0) { true } }
        }

    // Return the first selected node for which stop returns true, in preorder.
    private fun walk(
        masks: Masks,
        node: AccessibilityNodeInfo,
        cfg: ViewConfig,
        depth: Int,
        stop: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (selected(masks, node, cfg) && stop(node)) return node
        if (cfg.maxDepth < 0 || depth < cfg.maxDepth) {
            for (child in children(masks, node)) {
                walk(masks, child, cfg, depth + 1, stop)?.let { return it }
            }
        }
        return null
    }

    // a node survives into a tree render if it is selected itself or has any
    // selected descendant, so container structure around matches is preserved.
    private fun treeJson(masks: Masks, node: AccessibilityNodeInfo?, cfg: ViewConfig, depth: Int): JSONObject? {
        if (node == null) return null
        // Misses are common while polling. Allocate only for surviving children.
        var descendants: JSONArray? = null
        if (cfg.maxDepth < 0 || depth < cfg.maxDepth) {
            for (child in children(masks, node)) {
                val row = treeJson(masks, child, cfg, depth + 1) ?: continue
                descendants = (descendants ?: JSONArray()).put(row)
            }
        }
        if (!selected(masks, node, cfg) && descendants == null) return null
        return nodeJson(masks, node, cfg.jsonFields).also {
            if ("children" in cfg.jsonFields && descendants != null) it.put("children", descendants)
        }
    }

    private fun selected(masks: Masks, node: AccessibilityNodeInfo, cfg: ViewConfig): Boolean =
        passesFilter(masks, node, cfg) && matchesQuery(masks, node, cfg)

    private fun passesFilter(masks: Masks, node: AccessibilityNodeInfo, cfg: ViewConfig): Boolean {
        cfg.pkg?.let { if (node.packageName?.toString() != it) return false }
        return cfg.filters.all { matchesFilter(masks, node, it) }
    }

    private fun matchesFilter(masks: Masks, node: AccessibilityNodeInfo, name: String): Boolean = when (name) {
        "interactive" -> actionable(node)
        "text" -> textOf(masks, node) != null || descOf(masks, node) != null
        "visible" -> node.isVisibleToUser
        else -> true
    }

    // the actions mimic can actually perform on a node. focusability is not one
    // of them, so a focusable-only container is never offered as somewhere to
    // tap -- it still appears under filter=all.
    private fun actionable(node: AccessibilityNodeInfo): Boolean =
        node.isClickable || node.isLongClickable || node.isEditable ||
            node.isScrollable || node.isCheckable

    private fun matchesQuery(masks: Masks, node: AccessibilityNodeInfo, cfg: ViewConfig): Boolean {
        val q = cfg.query ?: return true
        val hay = when (cfg.by ?: "text") {
            "id" -> node.viewIdResourceName
            "class" -> node.className?.toString()
            "desc" -> descOf(masks, node)
            else -> textOf(masks, node)
        } ?: return false
        return when (cfg.match) {
            "exact" -> hay == q
            "regex" -> runCatching { cfg.pattern?.containsMatchIn(hay) == true }.getOrDefault(false)
            else -> hay.contains(q, ignoreCase = true)
        }
    }

    private fun nodeJson(masks: Masks, node: AccessibilityNodeInfo, fields: Set<String>): JSONObject {
        val o = JSONObject()
        val r = Rect().also { node.getBoundsInScreen(it) }
        if ("class" in fields) node.className?.let { o.put("class", it.toString()) }
        if ("text" in fields) textOf(masks, node)?.let { o.put("text", it) }
        if ("desc" in fields) descOf(masks, node)?.let { o.put("desc", it) }
        // omitted when text/desc already carries it, so a node that names itself
        // is not serialized twice.
        if ("label" in fields) labelOf(masks, node)
            ?.takeUnless { it == o.optString("text") || it == o.optString("desc") }
            ?.let { o.put("label", it) }
        if ("id" in fields) node.viewIdResourceName?.let { o.put("id", it) }
        if ("bounds" in fields) o.put("bounds", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
        if ("center" in fields) o.put("center", JSONArray(listOf(r.centerX(), r.centerY())))
        if ("actions" in fields) o.put("actions", JSONArray(actionsOf(node)))
        return o
    }

    // one terse line per node, a tab-delimited column per field -- by default
    // "cx,cy<tab>class<tab>label<tab>id". built for llm context budgets;
    // everything needed to click is on the line.
    private fun compactLine(masks: Masks, node: AccessibilityNodeInfo, fields: List<String>): String {
        val r = Rect().also { node.getBoundsInScreen(it) }
        return fields.joinToString("\t") { field ->
            // collapse tabs/newlines so each node stays on one line whatever its
            // text content.
            compactValue(masks, node, r, field).replace(WHITESPACE, " ").trim()
        }
    }

    private fun compactValue(masks: Masks, node: AccessibilityNodeInfo, r: Rect, field: String): String = when (field) {
        "center" -> "${r.centerX()},${r.centerY()}"
        "bounds" -> "${r.left},${r.top},${r.right},${r.bottom}"
        "class" -> node.className?.toString()?.substringAfterLast('.') ?: ""
        "label" -> labelOf(masks, node) ?: ""
        "text" -> textOf(masks, node) ?: ""
        "desc" -> descOf(masks, node) ?: ""
        "id" -> node.viewIdResourceName?.substringAfterLast('/') ?: ""
        "actions" -> actionsOf(node).joinToString(",")
        else -> ""
    }

    private val WHITESPACE = Regex("[\\t\\r\\n]+")

    // what stands for the text and description of a password field, whatever is in it: not
    // even its length, or that it is empty, gets out.
    const val MASK = "[password]"

    private val PASSWORD_TYPES = setOf(
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
    )

    fun secret(node: AccessibilityNodeInfo): Boolean = masks(node).standalone(node)

    private fun platformSecret(node: AccessibilityNodeInfo): Boolean =
        node.isPassword ||
            (node.inputType and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) in PASSWORD_TYPES ||
            ((node.viewIdResourceName == CREDENTIAL_ID || node.viewIdResourceName in AUDIT_IDS) &&
                node.packageName?.toString() == BuildConfig.APPLICATION_ID)

    private fun masks(root: AccessibilityNodeInfo?): Masks {
        // Android rejects connection queries on unsealed, fabricated nodes.
        // Treat them as detached, never as keyboard windows.
        val keyboard = try {
            root?.window?.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        } catch (_: IllegalStateException) {
            false
        }
        return PasswordMask(object : PasswordNodes<AccessibilityNodeInfo> {
            override fun read(node: AccessibilityNodeInfo) = fieldInfo(node, keyboard)
            override fun childList(node: AccessibilityNodeInfo) = NodeTree.rawChildren(node).toList()
            override fun parent(node: AccessibilityNodeInfo) = connection { node.parent }
            override fun label(node: AccessibilityNodeInfo) = connection { node.labeledBy }
        })
    }

    private fun connection(query: () -> AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        try { query() } catch (_: IllegalStateException) { null }

    internal fun fieldInfo(node: AccessibilityNodeInfo, keyboard: Boolean): FieldInfo {
        val kind = node.className?.toString().orEmpty()
        return FieldInfo(
            text = node.text?.toString().orEmpty(), desc = node.contentDescription?.toString().orEmpty(),
            hint = node.hintText?.toString().orEmpty(), id = node.viewIdResourceName?.substringAfterLast('/').orEmpty(),
            field = node.isEditable || kind.endsWith("EditText"), single = node.maxTextLength == 1,
            platformSecret = platformSecret(node), clickable = node.isClickable, button = kind.endsWith("Button"),
            page = node.isScrollable || kind.endsWith("WebView"), keyboard = keyboard, count = node.childCount,
        )
    }

    // R.id.creds, as android reports it.
    private const val CREDENTIAL_ID = "${BuildConfig.APPLICATION_ID}:id/creds"

    // R.id.audit_state and R.id.audit_list.
    private val AUDIT_IDS = setOf("${BuildConfig.APPLICATION_ID}:id/audit_state", "${BuildConfig.APPLICATION_ID}:id/audit_list",
        "${BuildConfig.APPLICATION_ID}:id/session_receipt", "${BuildConfig.APPLICATION_ID}:id/latest",
        "${BuildConfig.APPLICATION_ID}:id/session_status")

    // Geometry checks must still visit hidden subtrees. A visible child can
    // extend beyond the bounds of an invisible password wrapper.
    fun showsSecret(node: AccessibilityNodeInfo): Boolean =
        anySecret(masks(node), node, false) { it.isVisibleToUser || it.isFocused }

    fun secretAt(root: AccessibilityNodeInfo, x: Int, y: Int): Boolean =
        anySecret(masks(root), root, false) { node ->
            node.isVisibleToUser && Rect().also { node.getBoundsInScreen(it) }.contains(x, y)
        }

    private fun anySecret(
        masks: Masks,
        node: AccessibilityNodeInfo,
        inherited: Boolean,
        matches: (AccessibilityNodeInfo) -> Boolean,
    ): Boolean {
        val masked = inherited || masks.protectedField(node)
        return (masked && matches(node)) || masks.rawChildren(node).any { anySecret(masks, it, masked, matches) }
    }

    // every visible node with this point in its bounds. a node may reach outside its parent.
    private fun at(node: AccessibilityNodeInfo, x: Int, y: Int): Sequence<AccessibilityNodeInfo> = sequence {
        if (node.isVisibleToUser && Rect().also { node.getBoundsInScreen(it) }.contains(x, y)) yield(node)
        for (child in rawChildren(node)) yieldAll(at(child, x, y))
    }

    // what a touch at a point, or a click on a node, may be about: the texts of what is
    // there and of all that it is in, short of anything else that can be clicked by itself.
    fun namesAt(root: AccessibilityNodeInfo, x: Int, y: Int): List<String> =
        at(root, x, y).toList().flatMap { names(it) }.distinct()

    fun namesAround(node: AccessibilityNodeInfo): List<String> =
        generateSequence(node) { it.parent }.toList().flatMap { names(it) }.distinct()

    private fun names(node: AccessibilityNodeInfo): List<String> =
        guardNames(platformSecret(node), node.isEditable || node.className?.toString().orEmpty().endsWith("EditText"),
            node.text, node.contentDescription) +
            rawChildren(node).filterNot { it.isClickable }.toList().flatMap { names(it) }

    // Output and queries never descend into a protected field.
    private fun children(masks: Masks, node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        if (masks.protectedField(node)) emptySequence()
        else masks.rawChildren(node).asSequence()

    private fun rawChildren(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        (0 until node.childCount).asSequence().mapNotNull { node.getChild(it) }

    // the only two places that return what a node says. queries go through them too, or a
    // client could guess a password by what matches.
    private fun textOf(masks: Masks, node: AccessibilityNodeInfo): String? =
        if (masks.protectedField(node)) MASK else node.text?.toString()?.takeIf { it.isNotEmpty() }

    private fun descOf(masks: Masks, node: AccessibilityNodeInfo): String? =
        if (masks.protectedField(node)) MASK else node.contentDescription?.toString()?.takeIf { it.isNotEmpty() }

    // the node's name: its own text or content-description, else -- for a node
    // that can be acted on -- the text of its descendants. a clickable row whose
    // name lives in child TextViews is the dominant android pattern, and without
    // this a screen of them reads as indistinguishable containers.
    // AccessibilityNodeInfo equality compares the window and source node.
    // Keep the label separately, since a recycled row may reuse that identity.
    data class Control(
        val node: AccessibilityNodeInfo, val target: AccessibilityNodeInfo,
        val label: String, val text: String?, val description: String?, val targetDescription: String?,
    ) {
        fun details() = listOfNotNull(text, description, targetDescription).distinct().filter { it != label }
    }

    fun control(node: AccessibilityNodeInfo, target: AccessibilityNodeInfo = node): Control {
        val mask = masks(target)
        val label = labelOf(mask, target) ?: target.viewIdResourceName ?: target.className?.toString() ?: "unlabelled"
        return Control(node, target, label, textOf(mask, node), descOf(mask, node), descOf(mask, target))
    }

    private fun labelOf(masks: Masks, node: AccessibilityNodeInfo): String? =
        textOf(masks, node) ?: descOf(masks, node) ?: if (actionable(node)) inheritedLabel(masks, node) else null

    private fun inheritedLabel(masks: Masks, node: AccessibilityNodeInfo): String? {
        val parts = ArrayList<String>()
        gatherText(masks, node, 0, parts)
        return parts.takeIf { it.isNotEmpty() }?.joinToString(LABEL_JOIN)
    }

    // descent stops at a descendant that is itself clickable: that text names the
    // child, not this node. a row's title and summary both make the label, since
    // the summary is often what tells two rows apart.
    private fun gatherText(masks: Masks, node: AccessibilityNodeInfo, depth: Int, out: MutableList<String>) {
        if (depth >= LABEL_MAX_DEPTH) return
        for (child in children(masks, node)) {
            if (out.size >= LABEL_MAX_PARTS) return
            if (child.isClickable) continue
            val own = textOf(masks, child) ?: descOf(masks, child)
            if (own != null) out.add(own) else gatherText(masks, child, depth + 1, out)
        }
    }

    private fun actionsOf(node: AccessibilityNodeInfo): List<String> = buildList {
        if (node.isClickable) add("click")
        if (node.isLongClickable) add("long")
        if (node.isEditable) add("edit")
        if (node.isScrollable) add("scroll")
        if (node.isFocusable) add("focus")
        if (node.isCheckable) add("check")
        if (node.isChecked) add("checked")
        if (node.isSelected) add("selected")
    }
}
