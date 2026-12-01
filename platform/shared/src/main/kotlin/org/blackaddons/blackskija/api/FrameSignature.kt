package org.blackaddons.blackskija.api

import java.awt.Color

// Compared exactly, not hashed: a collision would put a stale frame on screen.
internal object FrameSignature {

    private const val INITIAL = 256

    private const val NONE = -1

    // Outside any 32-bit ARGB or size, and a null also leaves a ref, so it never equals a number either.
    private const val NULL = Long.MIN_VALUE

    private var values = LongArray(INITIAL)
    private var size = 0
    private val refs = ArrayList<Any?>()

    private var lastValues = LongArray(INITIAL)
    private var lastSize = NONE
    private val lastRefs = ArrayList<Any?>()

    // Set once the frame has been compared: whatever an op queues mid-replay must not join it.
    private var sealed = false

    // Something drawn this frame can change with no call changing: a borrowed Minecraft texture, an item, a video.
    var volatile = false
        private set

    fun sign(site: Any, args: Array<out Any?>) {
        if (sealed) return
        refs += site
        for (arg in args) add(arg)
    }

    fun markVolatile() {
        volatile = true
    }

    fun matchesLast(): Boolean {
        sealed = true
        if (volatile || size != lastSize || refs.size != lastRefs.size) return false
        for (i in 0 until size) if (values[i] != lastValues[i]) return false
        for (i in refs.indices) if (refs[i] != lastRefs[i]) return false
        return true
    }

    fun commit() {
        if (volatile) return invalidate()
        val swap = lastValues
        lastValues = values
        values = swap
        lastSize = size
        lastRefs.clear()
        lastRefs.addAll(refs)
    }

    fun invalidate() {
        lastSize = NONE
        lastRefs.clear()
    }

    fun reset() {
        size = 0
        refs.clear()
        sealed = false
        volatile = false
    }

    // Arrays, lists and maps go in element by element: a caller may refill one in place between frames.
    private fun add(arg: Any?) {
        when (arg) {
            null -> {
                value(NULL)
                refs += null
            }
            is Number -> value(arg.toDouble().toRawBits())
            is Boolean -> value(if (arg) 1L else 0L)
            is Color -> value(arg.rgb.toLong())
            is FloatArray -> {
                value(arg.size.toLong())
                for (v in arg) value(v.toDouble().toRawBits())
            }
            is List<*> -> {
                value(arg.size.toLong())
                for (e in arg) add(e)
            }
            is Map<*, *> -> {
                value(arg.size.toLong())
                for ((k, v) in arg) {
                    add(k)
                    add(v)
                }
            }
            else -> refs += arg
        }
    }

    private fun value(v: Long) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = v
    }
}
