package android.graphics

data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val isEmpty get() = left >= right || top >= bottom
    companion object {
        fun intersects(a: Rect, b: Rect) =
            a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
    }
}
