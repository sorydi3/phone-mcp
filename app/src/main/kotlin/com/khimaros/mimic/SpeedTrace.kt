package com.khimaros.mimic

import android.os.Trace

// Fixed labels only. Count slices per thread in a debug system trace.
internal enum class Stage {
    MCP_COMMAND, MCP_DATA, MCP_RPC, ACTIVE_ROOT, FIRST_MATCH, SELECT_ROWS, FORMAT_ROWS, TREE, SIGNATURE
}

internal inline fun <T> measured(stage: Stage, block: () -> T): T {
    if (!BuildConfig.DEBUG) return block()
    Trace.beginSection(stage.name)
    try {
        return block()
    } finally {
        Trace.endSection()
    }
}
