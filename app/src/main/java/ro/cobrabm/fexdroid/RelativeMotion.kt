package ro.cobrabm.fexdroid

/** Android reports fractional relative motion. XTEST only accepts whole pixels. */
internal class RelativeMotion(private val send: (Int, Int) -> Unit) {
    private var x = 0.0
    private var y = 0.0

    fun move(dx: Float, dy: Float) {
        if (!dx.isFinite() || !dy.isFinite()) return
        x += dx
        y += dy
        val ix = x.toInt()
        val iy = y.toInt()
        if (ix == 0 && iy == 0) return
        x -= ix
        y -= iy
        send(ix, iy)
    }

    fun reset() {
        x = 0.0
        y = 0.0
    }
}
