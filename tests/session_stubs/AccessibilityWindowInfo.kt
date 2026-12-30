package android.view.accessibility

data class AccessibilityWindowInfo(
    val id: Int, val type: Int, val owner: String?, val className: String?,
    val title: String?, val layer: Int, val isFocused: Boolean = false,
) {
    companion object {
        const val TYPE_APPLICATION = 1
        const val TYPE_INPUT_METHOD = 2
        const val TYPE_SYSTEM = 3
        const val TYPE_ACCESSIBILITY_OVERLAY = 4
        const val TYPE_SPLIT_SCREEN_DIVIDER = 5
    }
}
