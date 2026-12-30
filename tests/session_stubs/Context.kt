package android.content

interface Context {
    companion object { const val MODE_PRIVATE = 0 }
    val applicationContext: Context
    fun getSharedPreferences(name: String, mode: Int): SharedPreferences
}

interface SharedPreferences {
    fun edit(): Editor
    fun getString(key: String, fallback: String?): String?
    interface Editor {
        fun clear(): Editor
        fun putString(key: String, value: String): Editor
        fun apply()
        fun commit(): Boolean
    }
}
