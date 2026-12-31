package tv.own.owntv.core

/**
 * How many bytes [block] allocated on this thread. Counted by the JVM the tests run on, so it is exact there and
 * a good guide for a television, where the same objects are made. By reflection: android.jar does not know it.
 */
internal inline fun allocatedBy(block: () -> Unit): Long {
    val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
    val read = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
    @Suppress("DEPRECATION") val thread = Thread.currentThread().id
    val before = read.invoke(bean, thread) as Long
    block()
    return read.invoke(bean, thread) as Long - before
}
