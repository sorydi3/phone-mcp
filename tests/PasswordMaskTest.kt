package com.khimaros.mimic

private class Node(val info: FieldInfo, val children: List<Node> = emptyList()) {
    var parent: Node? = null
    var label: Node? = null
    init { children.forEach { it.parent = this } }
}

private fun label(text: String) = Node(FieldInfo(text = text))
private fun input(single: Boolean = false) = Node(FieldInfo(text = "example", field = true, single = single))
private fun group(vararg children: Node) = Node(FieldInfo(count = children.size), children.toList())

private class Fixture : PasswordNodes<Node> {
    var reads = 0
    var lists = 0
    var labels = 0
    override fun read(node: Node) = node.info.also { reads++ }
    override fun childList(node: Node) = node.children.also { lists++ }
    override fun parent(node: Node) = node.parent
    override fun label(node: Node) = node.label.also { labels++ }
}

private fun masked(node: Node) = PasswordMask(Fixture()).standalone(node)

fun main() {
    val login = input()
    group(Node(FieldInfo(text = "Contraseña", id = "pass_login_label")), login)
    check(masked(login))
    for (name in listOf("1Password", "Paste", "Pegar")) {
        check(name in guardNames(false, false, null, name))
        check(name in guardNames(false, false, name, null))
        check(guardNames(true, false, name, name).isEmpty())
        check(guardNames(false, true, name, name).isEmpty())
    }

    val wrapped = input()
    group(group(label("Contrasen\u0303a")), label(""), label(": *"), group(wrapped))
    check(masked(wrapped))
    val username = input()
    val password = input()
    group(group(label("Username"), username), group(label("Password"), password))
    check(!masked(username) && masked(password))
    val shown = input()
    val toggle = Node(FieldInfo(desc = "Show password", clickable = true))
    group(shown, toggle)
    check(masked(shown) && !masked(toggle))
    val copy = Node(FieldInfo(text = "123456", clickable = true))
    group(label("Código de seguridad"), copy)
    check(masked(copy))
    check(!masked(Node(FieldInfo(desc = "1Password", clickable = true))))
    check(!masked(Node(FieldInfo(desc = "PIN", keyboard = true))))
    check(masked(Node(FieldInfo(platformSecret = true, keyboard = true))))
    check(masked(input()))
    check(masked(input().also { it.parent = group(label("other")) }))
    for (id in listOf("loginPINCode", "userpasswordentry", "xpasswdx", "mypwdvalue", "micontraseñacampo")) {
        check(masked(Node(FieldInfo(id = id))))
    }
    for (word in listOf("PINs", "OTPs", "PINcode", "OTPcode", "loginPINs", "loginOTPs",
            "loginPINcode", "loginOTPcode", "PINcodeField", "OTPcodeField", "pincode", "otpcode")) {
        check(masked(Node(FieldInfo(id = word)))) { "id: $word" }
        check(masked(Node(FieldInfo(hint = word)))) { "hint: $word" }
        val target = input()
        group(label(word), target)
        check(masked(target)) { "sibling: $word" }
        val linked = input()
        group(linked)
        linked.label = label(word)
        check(masked(linked)) { "linked: $word" }
    }
    for (word in listOf("shopping", "spins", "SPIN", "PINE", "PINterest", "hotpot")) {
        check(!masked(Node(FieldInfo(id = word)))) { "ordinary id: $word" }
    }
    for (word in listOf("CVV", "CVC", "Código", "Contraseñas", "Passwords", "Code")) {
        val linked = input()
        group(linked)
        linked.label = label(word)
        check(masked(linked))
    }

    for (flat in listOf(true, false)) {
        val digits = List(6) { input(single = true) }.toTypedArray()
        if (flat) group(label("OTP"), *digits) else group(label("PIN"), group(*digits))
        check(digits.all { masked(it) })
    }
    for (reverse in listOf(false, true)) {
        for (missing in listOf(-1, 0, 3, 5)) {
            val cells = List(6) { input(single = it != missing) }
            val wrappedCells = cells.map { group(group(it)) }
            val row = listOf(label("OTP")) + wrappedCells
            group(*(if (reverse) row.reversed() else row).toTypedArray())
            check(cells.all { masked(it) } && wrappedCells.all { masked(it) })
            val combined = group(*cells.map { group(it) }.toTypedArray())
            group(label("PIN"), combined)
            check(masked(combined) && cells.all { masked(it) })
        }
    }
    val flatMixed = List(6) { input(it != 3) }
    group(label("OTP"), *flatMixed.toTypedArray())
    check(flatMixed.all { masked(it) })
    val mixed = group(input(), input(), input(true), input(true), input(true))
    group(label("OTP"), mixed)
    check(!masked(mixed))
    val first = input()
    val second = input()
    group(label("Password"), first, second)
    check(masked(first) && !masked(second))

    fun settings(title: String) = Node(FieldInfo(clickable = true, count = 1), listOf(label(title)))
    val rows = listOf(settings("Network"), settings("Passwords"), settings("Display"))
    group(*rows.toTypedArray())
    check(rows.all { !masked(it) && !masked(it.children.single()) })
    // A settings summary and a displayed secret have the same tree shape.
    for ((title, value) in listOf("Passwords" to "Manage accounts", "Password" to "example", "OTP" to "123456")) {
        for (reverse in listOf(false, true)) {
            val heading = label(title)
            val summary = label(value)
            val children = listOf(heading, summary)
            val row = Node(FieldInfo(clickable = true, count = 2), if (reverse) children.reversed() else children)
            group(settings("Network"), row, settings("Display"))
            check(!masked(row) && !masked(heading) && masked(summary)) { "$title reverse=$reverse" }
        }
    }
    val besideRow = input()
    group(settings("Passwords"), besideRow)
    check(masked(besideRow))
    for (length in listOf(64, 65)) {
        val target = input()
        group(label("Password ".padEnd(length, 'x')), target)
        check(masked(target) == (length == 64))
    }
    val helped = input()
    val action = Node(FieldInfo(text = "Help", button = true))
    group(label("Password"), action, label("At least eight characters"), group(helped))
    check(masked(helped) && !masked(action))
    val distant = input()
    group(label("Password"), label("one"), label("two"), distant)
    check(!masked(distant))
    val direct = input()
    group(direct, action, label("Contraseña"))
    check(masked(direct))

    fun container(vararg items: Node) = Node(FieldInfo(id = "password_form", count = items.size), items.toList())
    val large = container(input(), input(), label(""), label(""), label(""))
    check(!masked(large) && !masked(large.children.first()))
    check(masked(container(input(), label(""), label(""), label(""), label(""))))
    check(masked(container(*List(6) { input(it != 2) }.toTypedArray())))
    val only = input()
    group(label("Clave"), group(only, label(""), label(""), label(""), label("")))
    check(masked(only))
    val ordinary = input()
    val page = Node(FieldInfo(id = "password_page", text = "Password reset", desc = "Contraseña", page = true, count = 1),
        listOf(ordinary))
    check(!masked(page) && !masked(ordinary))
    val form = group(input(), input(), label(""), label(""), label(""))
    group(label("Password"), form)
    check(!masked(form))

    val fixture = Fixture()
    val mask = PasswordMask(fixture)
    val root = group(*List(1999) { label(if (it == 0) "OTP" else "-") }.toTypedArray())
    val start = System.nanoTime()
    repeat(5) {
        for (child in mask.rawChildren(root)) {
            if (child !== root.children.first()) check(mask.protectedField(child))
        }
    }
    check(fixture.reads <= 2000 && fixture.lists <= 2000 && fixture.labels == 1998)
    println("2000 nodes, five passes in ${(System.nanoTime() - start) / 1_000_000} ms")
}
