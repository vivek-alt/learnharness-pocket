package ai.learnharness.ui.md

/**
 * TeX → readable Unicode.
 *
 * The reference renders math with KaTeX. Android has no math layout engine in
 * the app's dependency budget, so this is an honest fallback: common symbols
 * become their Unicode glyphs, fractions collapse to `a⁄b`, scripts become
 * superscript/subscript runs where Unicode has them, and anything unknown
 * degrades to its command name without the backslash. It never throws and
 * never returns an empty string for non-empty input — a lesson always shows
 * something readable.
 */

private val SYMBOLS: Map<String, String> = mapOf(
    "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε",
    "varepsilon" to "ε", "zeta" to "ζ", "eta" to "η", "theta" to "θ", "vartheta" to "ϑ",
    "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ",
    "pi" to "π", "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "upsilon" to "υ", "phi" to "φ",
    "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
    "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ",
    "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
    "times" to "×", "cdot" to "·", "div" to "÷", "pm" to "±", "mp" to "∓",
    "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠",
    "approx" to "≈", "equiv" to "≡", "propto" to "∝", "sim" to "∼", "simeq" to "≃",
    "infty" to "∞", "partial" to "∂", "nabla" to "∇", "sum" to "∑", "prod" to "∏",
    "int" to "∫", "iint" to "∬", "oint" to "∮", "sqrt" to "√",
    "in" to "∈", "notin" to "∉", "subset" to "⊂", "subseteq" to "⊆", "supset" to "⊃",
    "cup" to "∪", "cap" to "∩", "emptyset" to "∅", "varnothing" to "∅",
    "forall" to "∀", "exists" to "∃", "neg" to "¬", "land" to "∧", "lor" to "∨",
    "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "leftrightarrow" to "↔",
    "Rightarrow" to "⇒", "Leftarrow" to "⇐", "Leftrightarrow" to "⇔",
    "mapsto" to "↦", "implies" to "⇒", "iff" to "⇔",
    "cdots" to "⋯", "ldots" to "…", "dots" to "…", "vdots" to "⋮", "ddots" to "⋱",
    "circ" to "∘", "degree" to "°", "angle" to "∠", "perp" to "⊥", "parallel" to "∥",
    "ell" to "ℓ", "hbar" to "ℏ", "Re" to "ℜ", "Im" to "ℑ", "aleph" to "ℵ",
    "star" to "⋆", "ast" to "∗", "bullet" to "•", "oplus" to "⊕", "otimes" to "⊗",
    "prime" to "′", "therefore" to "∴", "because" to "∵",
    "quad" to "  ", "qquad" to "    ", "space" to " ", "enspace" to " ",
    "left" to "", "right" to "", "big" to "", "Big" to "", "bigl" to "", "bigr" to "",
    "displaystyle" to "", "textstyle" to "", "limits" to "", "nolimits" to "",
    "begin" to "", "end" to "", "hline" to "", "mathrm" to "", "mathbf" to "",
    "mathit" to "", "mathbb" to "", "mathcal" to "", "mathsf" to "", "mathtt" to "",
    "operatorname" to "", "text" to "", "textbf" to "", "textit" to "", "emph" to "",
)

private val SUPERSCRIPTS: Map<Char, Char> = mapOf(
    '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵', '6' to '⁶',
    '7' to '⁷', '8' to '⁸', '9' to '⁹', '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽',
    ')' to '⁾', 'n' to 'ⁿ', 'i' to 'ⁱ', 'x' to 'ˣ', 'y' to 'ʸ', 'a' to 'ᵃ', 'b' to 'ᵇ',
    'c' to 'ᶜ', 'd' to 'ᵈ', 'e' to 'ᵉ', 'k' to 'ᵏ', 'm' to 'ᵐ', 'o' to 'ᵒ', 'p' to 'ᵖ',
    't' to 'ᵗ', 'u' to 'ᵘ', 'v' to 'ᵛ', 'w' to 'ʷ', 'T' to 'ᵀ',
)

private val SUBSCRIPTS: Map<Char, Char> = mapOf(
    '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄', '5' to '₅', '6' to '₆',
    '7' to '₇', '8' to '₈', '9' to '₉', '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍',
    ')' to '₎', 'a' to 'ₐ', 'e' to 'ₑ', 'h' to 'ₕ', 'i' to 'ᵢ', 'j' to 'ⱼ', 'k' to 'ₖ',
    'l' to 'ₗ', 'm' to 'ₘ', 'n' to 'ₙ', 'o' to 'ₒ', 'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ',
    't' to 'ₜ', 'u' to 'ᵤ', 'v' to 'ᵥ', 'x' to 'ₓ',
)

private val FRAC = Regex("""\\frac\s*\{([^{}]*)\}\s*\{([^{}]*)\}""")
private val SQRT = Regex("""\\sqrt\s*\{([^{}]*)\}""")
private val COMMAND = Regex("""\\[A-Za-z]+""")
private val SUPER_BRACED = Regex("""\^\s*\{([^{}]*)\}""")
private val SUPER_SINGLE = Regex("""\^\s*([0-9A-Za-z+\-])""")
private val SUB_BRACED = Regex("""_\s*\{([^{}]*)\}""")
private val SUB_SINGLE = Regex("""_\s*([0-9A-Za-z+\-])""")

fun texToReadable(tex: String): String {
    if (tex.isBlank()) return ""
    var s = tex.trim()

    // Unwrap \text{…}-style groups early: their content is prose, not math.
    repeat(3) {
        s = Regex("""\\(?:text|textrm|textbf|textit|mathrm|mathbf|mathit|mathbb|mathcal|mathsf|mathtt|operatorname|emph)\s*\{([^{}]*)\}""")
            .replace(s) { it.groupValues[1] }
    }
    // Nested fractions collapse a few levels; deeper ones stay as source.
    repeat(4) {
        s = FRAC.replace(s) { m -> "${m.groupValues[1]}⁄${m.groupValues[2]}" }
    }
    s = SQRT.replace(s) { m -> "√(${m.groupValues[1]})" }

    // Spacing commands before the generic command pass.
    s = s.replace("\\,", " ").replace("\\;", " ").replace("\\:", " ")
        .replace("\\!", "").replace("\\ ", " ")

    s = COMMAND.replace(s) { m ->
        val name = m.value.removePrefix("\\")
        SYMBOLS[name] ?: name
    }

    s = SUPER_BRACED.replace(s) { m -> script(m.groupValues[1], SUPERSCRIPTS, '^') }
    s = SUPER_SINGLE.replace(s) { m -> script(m.groupValues[1], SUPERSCRIPTS, '^') }
    s = SUB_BRACED.replace(s) { m -> script(m.groupValues[1], SUBSCRIPTS, '_') }
    s = SUB_SINGLE.replace(s) { m -> script(m.groupValues[1], SUBSCRIPTS, '_') }

    s = s.replace("{", "").replace("}", "")
        .replace("\\&", "&")
        .replace("&", " ")
        .replace("\\\\", " ")
        .replace("~", " ")

    val out = s.replace(Regex("""[ \t]+"""), " ").trim()
    // Never hand the renderer an empty string for non-empty TeX: an unknown
    // fragment still reads as its source rather than vanishing.
    return out.ifEmpty { tex.trim() }
}

/** Map every char, or keep the original `^x` / `_x` form when Unicode lacks it. */
private fun script(body: String, table: Map<Char, Char>, prefix: Char): String {
    val mapped = buildString {
        for (ch in body) {
            val glyph = table[ch] ?: return "$prefix$body"
            append(glyph)
        }
    }
    return mapped
}
