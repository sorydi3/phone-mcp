package com.khimaros.mimic

import android.os.SystemClock

// how much one client may ask for, whichever surfaces it uses. a client is known by its id
// once its token has been matched. until then all there is over http is the address, which
// every app on the device shares, so those requests are counted apart from the clients', and
// kept apart too: neither the rate of a client nor its place here can be used up by them. over
// intents there is not even that: android does not say who sent a broadcast.
object Limits {
    const val RATE_ERROR = "rate_limited: too many requests; wait a second, then try again"
    const val IN_PROGRESS_ERROR = "rate_limited: too many requests of this client are in progress; wait for one to end"
    const val BUSY_ERROR = "busy: too many requests are waiting; nothing was done, so try again"

    const val LABEL_ERROR = "label too long: ${Defaults.LABEL_MAX} characters at most; the code was not used up"

    // addresses that are kept track of. they come and go, and anyone may have many.
    private const val MAX_ADDRESSES = 256

    // the same for clients, but only as a size at which to tidy up: there are never more than
    // the user has made, and none of them may be turned away because of the others.
    private const val MANY_CLIENTS = 256

    // requests that may still be made at once, as of a time (SystemClock.elapsedRealtime).
    private class Budget(var left: Double, var at: Long)

    private val clients = HashMap<String, Budget>()
    private val addresses = HashMap<String, Budget>()
    private val inProgress = HashMap<String, Int>()

    // count a request of a client whose token was matched. false if it is one too many.
    @Synchronized
    fun allowClient(id: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (id !in clients && clients.size >= MANY_CLIENTS) tidy(clients, now)
        return take(clients, id, now)
    }

    // the same for a request without a valid token. also false if there are too many addresses.
    @Synchronized
    fun allowAddress(ip: String?): Boolean {
        val now = SystemClock.elapsedRealtime()
        val key = ip ?: ""
        if (key !in addresses && addresses.size >= MAX_ADDRESSES) {
            tidy(addresses, now)
            if (addresses.size >= MAX_ADDRESSES) return false
        }
        return take(addresses, key, now)
    }

    // one that is full again is as good as none.
    private fun tidy(budgets: HashMap<String, Budget>, now: Long) {
        budgets.entries.removeAll { filled(it.value, now) >= Defaults.RATE_BURST }
    }

    private fun take(budgets: HashMap<String, Budget>, key: String, now: Long): Boolean {
        val budget = budgets.getOrPut(key) { Budget(Defaults.RATE_BURST, now) }
        budget.left = filled(budget, now)
        budget.at = now
        if (budget.left < 1) return false
        budget.left -= 1
        return true
    }

    private fun filled(budget: Budget, now: Long): Double =
        minOf(Defaults.RATE_BURST, budget.left + (now - budget.at) / 1000.0 * Defaults.RATE_PER_S)

    // a request of a client begins, and leave must follow. false if too many are in progress:
    // then it must not.
    @Synchronized
    fun enter(id: String): Boolean {
        val running = inProgress[id] ?: 0
        if (running >= Host.MAX_CLIENT_REQUESTS) return false
        inProgress[id] = running + 1
        return true
    }

    @Synchronized
    fun leave(id: String) {
        val running = inProgress[id] ?: return
        if (running > 1) inProgress[id] = running - 1 else inProgress.remove(id)
    }
}
