package com.khimaros.mimic

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream

// the one file with all that Storage saves, and the steps of replacing it: write the new
// content beside it (prepare), put that in its place (land), and make the new name survive
// a power loss (sync). rename() replaces a file at once or not at all, so whoever reads it
// gets one whole content or the other. each step throws if it fails. only Storage calls
// them, off the main thread, and without Access's lock: they wait for the disk. land is the
// exception, and is called with it: it only renames what is already written. Anchor and WallClock
// each keep a small file of their own in the same way.
open class StateFile(private val dir: File, name: String = NAME) {
    // a context may bring its own: the debug build has one where steps fail.
    interface Source {
        val stateFile: StateFile
        val anchor: Anchor

        // the user is being told that a change might not survive a power loss.
        fun toldUnsynced() {}
    }

    private val file = File(dir, name)
    private val next = File(dir, "$name.new")

    // null only if there is no such file. anything else that prevents reading it throws.
    open fun read(): ByteArray? = if (absent(file)) null else file.readBytes()

    // the file itself is not touched. what is left of an earlier try is overwritten.
    open fun prepare(content: ByteArray) {
        FileOutputStream(next).use {
            it.write(content)
            it.fd.sync()
        }
    }

    open fun land() = Os.rename(next.path, file.path)

    // some file systems cannot sync a directory, and say EINVAL. that is a failure like any
    // other: nobody knows then whether the new name would survive.
    open fun sync() {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    // drop what prepare has left, if anything. nobody ever reads it, so it does not matter if this
    // fails. the file itself is not touched.
    fun discard() {
        next.delete()
    }

    companion object {
        const val NAME = "access.json"

        // whether there is no such file. File.exists() also says no if it cannot tell; this
        // throws then.
        internal fun absent(file: File): Boolean = try {
            Os.lstat(file.path)
            false
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
            true
        }
    }
}
