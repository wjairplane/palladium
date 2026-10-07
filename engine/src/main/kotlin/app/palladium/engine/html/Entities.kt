package app.palladium.engine.html

object Entities {
    val named: Map<String, String> = HashMap<String, String>().apply {
        val s = "amp=&;lt=<;gt=>;quot=\";apos=';nbsp= ;copy=©;reg=®;trade=™;hellip=…;mdash=—;ndash=–;lsquo=‘;rsquo=’;ldquo=“;rdquo=”;laquo=«;raquo=»;bull=•;middot=·;deg=°;plusmn=±;times=×;divide=÷;euro=€;pound=£;yen=¥;cent=¢;sect=§;para=¶;larr=←;rarr=→;uarr=↑;darr=↓;harr=↔;lArr=⇐;rArr=⇒;hearts=♥;check=✓;infin=∞;ne=≠;le=≤;ge=≥;sum=∑;minus=−;frac12=½;frac14=¼;frac34=¾;sup1=¹;sup2=²;sup3=³;micro=µ;iexcl=¡;iquest=¿;szlig=ß;" +
            "Agrave=À;Aacute=Á;Acirc=Â;Atilde=Ã;Auml=Ä;Aring=Å;AElig=Æ;Ccedil=Ç;Egrave=È;Eacute=É;Ecirc=Ê;Euml=Ë;Igrave=Ì;Iacute=Í;Icirc=Î;Iuml=Ï;ETH=Ð;Ntilde=Ñ;Ograve=Ò;Oacute=Ó;Ocirc=Ô;Otilde=Õ;Ouml=Ö;Oslash=Ø;Ugrave=Ù;Uacute=Ú;Ucirc=Û;Uuml=Ü;Yacute=Ý;THORN=Þ;" +
            "agrave=à;aacute=á;acirc=â;atilde=ã;auml=ä;aring=å;aelig=æ;ccedil=ç;egrave=è;eacute=é;ecirc=ê;euml=ë;igrave=ì;iacute=í;icirc=î;iuml=ï;eth=ð;ntilde=ñ;ograve=ò;oacute=ó;ocirc=ô;otilde=õ;ouml=ö;oslash=ø;ugrave=ù;uacute=ú;ucirc=û;uuml=ü;yacute=ý;thorn=þ;yuml=ÿ;" +
            "alpha=α;beta=β;gamma=γ;delta=δ;epsilon=ε;lambda=λ;mu=μ;pi=π;sigma=σ;omega=ω;Omega=Ω;Delta=Δ;Sigma=Σ;Pi=Π;theta=θ;phi=φ;" +
            "dagger=†;Dagger=‡;permil=‰;lsaquo=‹;rsaquo=›;sbquo=‚;bdquo=„;ensp= ;emsp= ;thinsp= ;zwnj=‌;zwj=‍;shy=­;oline=‾;spades=♠;clubs=♣;diams=♦;star=☆;radic=√;asymp=≈;equiv=≡;prop=∝;part=∂;nabla=∇;forall=∀;exist=∃;empty=∅;isin=∈;cap=∩;cup=∪;and=∧;or=∨;not=¬;macr=¯;acute=´;cedil=¸;ordf=ª;ordm=º;curren=¤;brvbar=¦;uml=¨;lceil=⌈;rceil=⌉;lfloor=⌊;rfloor=⌋;loz=◊"
        for (p in s.split(';')) { val i = p.indexOf('='); if (i > 0) put(p.substring(0, i), p.substring(i + 1)) }
    }
    private val legacy = setOf("amp", "lt", "gt", "quot", "nbsp", "copy", "reg", "AElig", "Aacute", "Acirc", "Agrave", "Aring", "Atilde", "Auml", "Ccedil", "Eacute", "Ecirc", "Egrave", "Euml", "Iacute", "Icirc", "Igrave", "Iuml", "Ntilde", "Oacute", "Ocirc", "Ograve", "Oslash", "Otilde", "Ouml", "Uacute", "Ucirc", "Ugrave", "Uuml", "aacute", "acirc", "agrave", "aring", "atilde", "auml", "ccedil", "eacute", "ecirc", "egrave", "euml", "iacute", "icirc", "igrave", "iuml", "ntilde", "oacute", "ocirc", "ograve", "oslash", "otilde", "ouml", "szlig", "uacute", "ucirc", "ugrave", "uuml", "yuml", "deg", "plusmn", "times", "divide", "laquo", "raquo", "middot", "para", "sect", "pound", "yen", "cent", "micro", "not", "shy")

    private val cp1252 = intArrayOf(0x20AC, 0x81, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021, 0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0x8D, 0x017D, 0x8F, 0x90, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014, 0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0x9D, 0x017E, 0x0178)

    /** Decode a char reference at s[i] == '&'. Returns (text, consumedLength) or null. */
    fun decode(s: String, i: Int, inAttr: Boolean): Pair<String, Int>? {
        var j = i + 1
        if (j >= s.length) return null
        if (s[j] == '#') {
            j++
            val hex = j < s.length && (s[j] == 'x' || s[j] == 'X')
            if (hex) j++
            val st = j
            while (j < s.length && (if (hex) s[j].isHex() else s[j] in '0'..'9')) j++
            if (j == st) return null
            var cp = s.substring(st, j).toLongOrNull(if (hex) 16 else 10) ?: 0xFFFD
            if (j < s.length && s[j] == ';') j++
            if (cp == 0L || cp > 0x10FFFF || cp in 0xD800..0xDFFF) cp = 0xFFFD
            if (cp in 0x80..0x9F) cp = cp1252[(cp - 0x80).toInt()].toLong()
            return String(Character.toChars(cp.toInt())) to (j - i)
        }
        val st = j
        while (j < s.length && s[j].isLetterOrDigit()) j++
        val name = s.substring(st, j)
        if (j < s.length && s[j] == ';' && named.containsKey(name)) return named[name]!! to (j + 1 - i)
        // legacy no-semicolon forms: longest prefix
        for (k in name.length downTo 2) {
            val p = name.substring(0, k)
            if (p in legacy) {
                val next = if (st + k < s.length) s[st + k] else ' '
                if (inAttr && (next == '=' || next.isLetterOrDigit())) return null
                return named[p]!! to (1 + k)
            }
        }
        return null
    }
    private fun Char.isHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
