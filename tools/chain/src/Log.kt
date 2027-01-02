package android.util

object Log {
    fun i(tag: String, text: String) = System.err.println("$tag $text")

    fun w(tag: String, text: String) = System.err.println("$tag $text")
}
