package app.palladium.engine.layout

object ListStyles {
    fun isBullet(t: String) = t == "disc" || t == "circle" || t == "square" || t == "disclosure-open" || t == "disclosure-closed"

    fun bulletChar(t: String) = when (t) { "disc" -> "•"; "circle" -> "◦"; "square" -> "▪"; "disclosure-open" -> "▾"; "disclosure-closed" -> "▸"; else -> "•" }

    private fun alpha(n: Int, base: Char): String {
        if (n <= 0) return n.toString()
        var x = n; val sb = StringBuilder()
        while (x > 0) { x--; sb.append(base + (x % 26)); x /= 26 }
        return sb.reverse().toString()
    }
    private fun roman(n: Int, upper: Boolean): String {
        if (n <= 0 || n >= 4000) return n.toString()
        val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val s = arrayOf("m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i")
        var x = n; val sb = StringBuilder()
        for (i in v.indices) while (x >= v[i]) { sb.append(s[i]); x -= v[i] }
        return if (upper) sb.toString().uppercase() else sb.toString()
    }
    private fun digits(n: Int, zero: Int): String = n.toString().map { (zero + (it - '0')).toChar() }.joinToString("")

    /** Text of the marker counter (without suffix). Returns null for "none". */
    fun format(type: String, n: Int): String? = when (type) {
        "none" -> null
        "decimal" -> n.toString()
        "decimal-leading-zero" -> (if (n in 0..9) "0$n" else n.toString())
        "lower-alpha", "lower-latin" -> alpha(n, 'a')
        "upper-alpha", "upper-latin" -> alpha(n, 'A')
        "lower-roman" -> roman(n, false)
        "upper-roman" -> roman(n, true)
        "lower-greek" -> if (n in 1..24) "αβγδεζηθικλμνξοπρστυφχψω"[n - 1].toString() else n.toString()
        "arabic-indic" -> digits(n, 0x660)
        "devanagari" -> digits(n, 0x966)
        "bengali" -> digits(n, 0x9e6)
        "thai" -> digits(n, 0xe50)
        "hiragana" -> if (n in 1..46) "あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほまみむめもやゆよらりるれろわをん"[n - 1].toString() else n.toString()
        "katakana" -> if (n in 1..46) "アイウエオカキクケコサシスセソタチツテトナニヌネノハヒフヘホマミムメモヤユヨラリルレロワヲン"[n - 1].toString() else n.toString()
        "disc", "circle", "square" -> bulletChar(type)
        else -> n.toString()
    }
}
