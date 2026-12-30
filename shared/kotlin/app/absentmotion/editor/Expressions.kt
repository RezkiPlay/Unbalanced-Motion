package app.absentmotion.editor

import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.NumberRef
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.ValueLink
import app.absentmotion.model.XmlNode
import app.absentmotion.model.effects
import app.absentmotion.model.floats
import app.absentmotion.model.formatFloats
import app.absentmotion.model.keyframes
import app.absentmotion.model.valueAt
import app.absentmotion.model.valueLink
import app.absentmotion.model.withKeyframes
import app.absentmotion.model.withValueLink
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

data class ExpressionPreset(val nameKey: String, val label: String, val formula: String)

data class StoredExpression(
    val ref: PropRef,
    val component: Int,
    val formula: String,
)

data class ExpressionEvalContext(
    val scene: Scene,
    val layer: Layer,
    val baseNode: XmlNode?,
    val target: NumberRef,
    val defaultVector: FloatArray,
    val timeSec: Double,
    val localT: Float,
    val frame: Int,
    val fps: Int,
    val durationSec: Double,
)

object ExpressionEngine {
    private const val EXPR_TAG = "expression"
    private const val EXPR_BACKUP_TAG = "expressionBackup"
    const val SLIDER_EFFECT_ID = "absent.slidercontrol"

    val presets = listOf(
        ExpressionPreset("wiggle", "Wiggle", "wiggle(2.5, 18)"),
        ExpressionPreset("loop_cycle", "Loop Cycle", "loopOut(\"cycle\")"),
        ExpressionPreset("loop_pingpong", "Loop Ping-Pong", "loopOut(\"pingpong\")"),
        ExpressionPreset("inertia", "Inertia / Overshoot", "inertia(0.15, 2.5, 4.0)"),
        ExpressionPreset("bounce", "Bounce", "value + bounce(35, 3.0, 2.5)"),
        ExpressionPreset("sine", "Sine Wave", "value + sin(time * 4) * 20"),
        ExpressionPreset("pulse", "Beat Pulse", "value + pulse(2, 0.3) * 15"),
        ExpressionPreset("slider", "Master Slider 1", "value + slider(1)"),
    )

    // ----- Tokenizer & Recursive Descent AST -----

    private sealed class Token {
        data class Num(val v: Double) : Token()
        data class Str(val v: String) : Token()
        data class Ident(val v: String) : Token()
        data class Sym(val v: String) : Token()
        data object Eof : Token()
    }

    sealed class ExprNode {
        data class Const(val v: Double) : ExprNode()
        data class StrLit(val v: String) : ExprNode()
        data class Var(val name: String) : ExprNode()
        data class Unary(val op: String, val inner: ExprNode) : ExprNode()
        data class Binary(val op: String, val left: ExprNode, val right: ExprNode) : ExprNode()
        data class Ternary(val cond: ExprNode, val yes: ExprNode, val no: ExprNode) : ExprNode()
        data class Call(val name: String, val args: List<ExprNode>) : ExprNode()
        data class Member(val receiver: ExprNode, val prop: String) : ExprNode()
    }

    private fun tokenize(src: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() || (c == '.' && i + 1 < n && src[i + 1].isDigit()) -> {
                    val start = i
                    while (i < n && (src[i].isDigit() || src[i] == '.')) i++
                    if (i < n && (src[i] == 'e' || src[i] == 'E')) {
                        i++
                        if (i < n && (src[i] == '+' || src[i] == '-')) i++
                        while (i < n && src[i].isDigit()) i++
                    }
                    val num = src.substring(start, i).toDoubleOrNull()
                        ?: throw IllegalArgumentException("Invalid number: ${src.substring(start, i)}")
                    out += Token.Num(num)
                }
                c == '"' || c == '\'' -> {
                    val quote = c
                    i++
                    val sb = StringBuilder()
                    while (i < n && src[i] != quote) {
                        if (src[i] == '\\' && i + 1 < n) {
                            i++
                            sb.append(src[i++])
                        } else {
                            sb.append(src[i++])
                        }
                    }
                    if (i >= n) throw IllegalArgumentException("Unterminated string literal")
                    i++ // closing quote
                    out += Token.Str(sb.toString())
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    out += Token.Ident(src.substring(start, i))
                }
                i + 1 < n && src.substring(i, i + 2) in setOf("<=", ">=", "==", "!=", "&&", "||") -> {
                    out += Token.Sym(src.substring(i, i + 2))
                    i += 2
                }
                c in "+-*/%^().,?:<>!" -> {
                    out += Token.Sym(c.toString())
                    i++
                }
                else -> throw IllegalArgumentException("Unexpected character '$c' at position ${i + 1}")
            }
        }
        out += Token.Eof
        return out
    }

    private class Parser(private val tokens: List<Token>) {
        private var pos = 0
        private fun peek(): Token = tokens[pos]
        private fun next(): Token = tokens[pos++]
        private fun matchSym(s: String): Boolean {
            val t = peek()
            if (t is Token.Sym && t.v == s) { pos++; return true }
            return false
        }

        fun parse(): ExprNode {
            val expr = parseTernary()
            if (peek() !is Token.Eof) throw IllegalArgumentException("Unexpected token after expression")
            return expr
        }

        private fun parseTernary(): ExprNode {
            val cond = parseOr()
            if (!matchSym("?")) return cond
            val yes = parseTernary()
            if (!matchSym(":")) throw IllegalArgumentException("Expected ':' in conditional expression")
            val no = parseTernary()
            return ExprNode.Ternary(cond, yes, no)
        }

        private fun parseOr(): ExprNode {
            var left = parseAnd()
            while (matchSym("||")) left = ExprNode.Binary("||", left, parseAnd())
            return left
        }

        private fun parseAnd(): ExprNode {
            var left = parseEquality()
            while (matchSym("&&")) left = ExprNode.Binary("&&", left, parseEquality())
            return left
        }

        private fun parseEquality(): ExprNode {
            var left = parseComparison()
            while (true) {
                left = when {
                    matchSym("==") -> ExprNode.Binary("==", left, parseComparison())
                    matchSym("!=") -> ExprNode.Binary("!=", left, parseComparison())
                    else -> return left
                }
            }
        }

        private fun parseComparison(): ExprNode {
            var left = parseAddSub()
            while (true) {
                left = when {
                    matchSym("<=") -> ExprNode.Binary("<=", left, parseAddSub())
                    matchSym(">=") -> ExprNode.Binary(">=", left, parseAddSub())
                    matchSym("<") -> ExprNode.Binary("<", left, parseAddSub())
                    matchSym(">") -> ExprNode.Binary(">", left, parseAddSub())
                    else -> return left
                }
            }
        }

        private fun parseAddSub(): ExprNode {
            var left = parseMulDiv()
            while (true) {
                left = when {
                    matchSym("+") -> ExprNode.Binary("+", left, parseMulDiv())
                    matchSym("-") -> ExprNode.Binary("-", left, parseMulDiv())
                    else -> return left
                }
            }
        }

        private fun parseMulDiv(): ExprNode {
            var left = parsePower()
            while (true) {
                left = when {
                    matchSym("*") -> ExprNode.Binary("*", left, parsePower())
                    matchSym("/") -> ExprNode.Binary("/", left, parsePower())
                    matchSym("%") -> ExprNode.Binary("%", left, parsePower())
                    else -> return left
                }
            }
        }

        private fun parsePower(): ExprNode {
            val base = parseUnary()
            return if (matchSym("^")) ExprNode.Binary("^", base, parsePower()) else base
        }

        private fun parseUnary(): ExprNode = when {
            matchSym("-") -> ExprNode.Unary("-", parseUnary())
            matchSym("+") -> parseUnary()
            matchSym("!") -> ExprNode.Unary("!", parseUnary())
            else -> parsePostfix()
        }

        private fun parsePostfix(): ExprNode {
            var node = parsePrimary()
            while (matchSym(".")) {
                val id = next() as? Token.Ident ?: throw IllegalArgumentException("Expected property name after '.'")
                node = ExprNode.Member(node, id.v)
            }
            return node
        }

        private fun parsePrimary(): ExprNode = when (val t = next()) {
            is Token.Num -> ExprNode.Const(t.v)
            is Token.Str -> ExprNode.StrLit(t.v)
            is Token.Ident -> {
                if (matchSym("(")) {
                    val args = ArrayList<ExprNode>()
                    if (!matchSym(")")) {
                        do { args += parseTernary() } while (matchSym(","))
                        if (!matchSym(")")) throw IllegalArgumentException("Missing ')' after arguments to ${t.v}")
                    }
                    ExprNode.Call(t.v, args)
                } else {
                    ExprNode.Var(t.v)
                }
            }
            is Token.Sym -> {
                if (t.v == "(") {
                    val inner = parseTernary()
                    if (!matchSym(")")) throw IllegalArgumentException("Missing closing ')'")
                    inner
                } else {
                    throw IllegalArgumentException("Unexpected symbol '${t.v}'")
                }
            }
            is Token.Eof -> throw IllegalArgumentException("Unexpected end of expression")
        }
    }

    fun parse(formula: String): ExprNode {
        val trimmed = formula.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("Expression cannot be empty")
        return Parser(tokenize(trimmed)).parse()
    }

    fun validate(formula: String): String? = runCatching { parse(formula); null }.getOrElse { it.message ?: "Invalid expression" }

    // ----- Evaluator -----

    private fun hashNoise1D(i: Int, seed: Int): Double {
        var n = (i * 374761393) xor (seed * 668265263)
        n = (n xor (n ushr 13)) * 1274126177
        n = n xor (n ushr 16)
        return ((n and 0x7fffffff).toDouble() / 0x3fffffff.toDouble()) - 1.0
    }

    private fun smoothNoise(x: Double, seed: Int): Double {
        val i = floor(x).toInt()
        val f = x - i
        val u = f * f * (3.0 - 2.0 * f)
        val a = hashNoise1D(i, seed)
        val b = hashNoise1D(i + 1, seed)
        return a + (b - a) * u
    }

    private fun evalBaseComponent(ctx: ExpressionEvalContext, tOverride: Float = ctx.localT): Double {
        val arr = floats(ctx.baseNode?.valueAt(tOverride.coerceIn(0f, 1f)), ctx.defaultVector)
        return arr.getOrElse(ctx.target.component) { ctx.defaultVector.getOrElse(ctx.target.component) { 0f } }.toDouble()
    }

    private fun evalLoopOut(ctx: ExpressionEvalContext, mode: String): Double {
        val keys = ctx.baseNode?.keyframes.orEmpty().sortedBy { it.t }
        if (keys.size < 2) return evalBaseComponent(ctx)
        val firstT = keys.first().t
        val lastT = keys.last().t
        val span = (lastT - firstT).coerceAtLeast(1e-5f)
        val t = ctx.localT
        if (t <= lastT) return evalBaseComponent(ctx, t)
        val elapsed = t - firstT
        val cycles = floor((elapsed / span).toDouble()).toInt()
        val rem = (elapsed - cycles * span).coerceIn(0f, span)
        return when (mode.lowercase()) {
            "pingpong" -> {
                val mappedT = if ((cycles and 1) == 1) lastT - rem else firstT + rem
                evalBaseComponent(ctx, mappedT)
            }
            "offset" -> {
                val v0 = evalBaseComponent(ctx, firstT)
                val v1 = evalBaseComponent(ctx, lastT)
                val base = evalBaseComponent(ctx, firstT + rem)
                base + cycles * (v1 - v0)
            }
            "continue" -> {
                val eps = (span * 0.01f).coerceAtLeast(1e-4f)
                val vEnd = evalBaseComponent(ctx, lastT)
                val vPrev = evalBaseComponent(ctx, (lastT - eps).coerceAtLeast(firstT))
                val slope = (vEnd - vPrev) / eps
                vEnd + slope * (t - lastT)
            }
            else -> evalBaseComponent(ctx, firstT + rem) // "cycle"
        }
    }

    private fun evalLoopIn(ctx: ExpressionEvalContext, mode: String): Double {
        val keys = ctx.baseNode?.keyframes.orEmpty().sortedBy { it.t }
        if (keys.size < 2) return evalBaseComponent(ctx)
        val firstT = keys.first().t
        val lastT = keys.last().t
        val span = (lastT - firstT).coerceAtLeast(1e-5f)
        val t = ctx.localT
        if (t >= firstT) return evalBaseComponent(ctx, t)
        val before = firstT - t
        val cycles = floor((before / span).toDouble()).toInt()
        val rem = (before - cycles * span).coerceIn(0f, span)
        return when (mode.lowercase()) {
            "pingpong" -> {
                val mappedT = if ((cycles and 1) == 0) firstT + rem else lastT - rem
                evalBaseComponent(ctx, mappedT)
            }
            else -> evalBaseComponent(ctx, lastT - rem)
        }
    }

    private fun evalInertia(ctx: ExpressionEvalContext, amp: Double, freq: Double, decay: Double): Double {
        val keys = ctx.baseNode?.keyframes.orEmpty().sortedBy { it.t }
        if (keys.size < 2) return evalBaseComponent(ctx)
        val last = keys.lastOrNull { it.t <= ctx.localT } ?: return evalBaseComponent(ctx)
        val dtNorm = ctx.localT - last.t
        if (dtNorm <= 0f) return evalBaseComponent(ctx)
        val prevIdx = (keys.indexOf(last) - 1).coerceAtLeast(0)
        val prev = keys[prevIdx]
        val segDur = ((last.t - prev.t) * ctx.durationSec).coerceAtLeast(1e-4)
        val vNow = evalBaseComponent(ctx, last.t)
        val epsT = ((last.t - prev.t) * 0.05f).coerceAtLeast(1e-4f)
        val vBefore = evalBaseComponent(ctx, (last.t - epsT).coerceAtLeast(prev.t))
        val velocity = (vNow - vBefore) / (epsT * ctx.durationSec.coerceAtLeast(1e-4))
        val elapsedSec = dtNorm * ctx.durationSec
        val wave = sin(freq * elapsedSec * 2.0 * PI) / exp(decay * elapsedSec)
        val cappedVel = velocity.coerceIn(-5000.0, 5000.0)
        return vNow + cappedVel * amp * wave / max(1.0, freq * 2.0 * PI) * (if (segDur > 0) 1.0 else 0.0)
    }

    private fun readSliderValue(scene: Scene, layerName: String?, sliderIdx: Int, atMs: Int): Double {
        val clamped = sliderIdx.coerceIn(1, 4)
        val propName = "slider$clamped"
        val controlLayer = if (layerName != null) {
            scene.layers.firstOrNull { it.label.equals(layerName, ignoreCase = true) }
        } else {
            scene.layers.firstOrNull { l -> l.effects.any { it["id"] == SLIDER_EFFECT_ID } }
        } ?: return 0.0
        val fxIdx = controlLayer.effects.indexOfFirst { it["id"] == SLIDER_EFFECT_ID }
        if (fxIdx < 0) return 0.0
        val local = controlLayer.at(atMs, scene.fps)
        return local.element(PropRef(PropRef.Kind.Effect, propName, fxIdx))?.valueAt(local.t)?.toDoubleOrNull() ?: 0.0
    }

    private fun readLayerProp(scene: Scene, layerName: String, prop: String, atMs: Int): Double {
        val target = scene.layers.firstOrNull { it.label.equals(layerName, ignoreCase = true) } ?: return 0.0
        val local = target.at(atMs, scene.fps)
        return when (prop.lowercase()) {
            "x", "pos_x", "location_x" -> local.location.getOrElse(0) { 0f }.toDouble()
            "y", "pos_y", "location_y" -> local.location.getOrElse(1) { 0f }.toDouble()
            "z", "pos_z", "location_z" -> local.location.getOrElse(2) { 0f }.toDouble()
            "rot", "rotation" -> local.transform("rotation", 0f)[0].toDouble()
            "sx", "scalex", "scale_x" -> local.scale.getOrElse(0) { 1f }.toDouble()
            "sy", "scaley", "scale_y" -> local.scale.getOrElse(1) { 1f }.toDouble()
            "opacity", "alpha" -> local.opacity.toDouble()
            "slider1" -> readSliderValue(scene, layerName, 1, atMs)
            "slider2" -> readSliderValue(scene, layerName, 2, atMs)
            "slider3" -> readSliderValue(scene, layerName, 3, atMs)
            "slider4" -> readSliderValue(scene, layerName, 4, atMs)
            else -> 0.0
        }
    }

    fun evaluate(ast: ExprNode, ctx: ExpressionEvalContext): Double {
        fun num(n: ExprNode): Double = evaluate(ast = n, ctx = ctx)
        fun str(n: ExprNode): String = (n as? ExprNode.StrLit)?.v
            ?: (n as? ExprNode.Var)?.name
            ?: num(n).toString()

        val result = when (ast) {
            is ExprNode.Const -> ast.v
            is ExprNode.StrLit -> ast.v.toDoubleOrNull() ?: 0.0
            is ExprNode.Var -> when (ast.name.lowercase()) {
                "time" -> ctx.timeSec
                "t" -> ctx.localT.toDouble()
                "frame" -> ctx.frame.toDouble()
                "fps" -> ctx.fps.toDouble()
                "duration" -> ctx.durationSec
                "value" -> evalBaseComponent(ctx)
                "pi" -> PI
                "e" -> kotlin.math.E
                else -> throw IllegalArgumentException("Unknown variable '${ast.name}'")
            }
            is ExprNode.Unary -> when (ast.op) {
                "-" -> -num(ast.inner)
                "!" -> if (num(ast.inner) == 0.0) 1.0 else 0.0
                else -> num(ast.inner)
            }
            is ExprNode.Binary -> {
                val l = num(ast.left)
                val r = num(ast.right)
                when (ast.op) {
                    "+" -> l + r
                    "-" -> l - r
                    "*" -> l * r
                    "/" -> if (abs(r) < 1e-9) 0.0 else l / r
                    "%" -> if (abs(r) < 1e-9) 0.0 else l % r
                    "^" -> l.pow(r)
                    "<" -> if (l < r) 1.0 else 0.0
                    "<=" -> if (l <= r) 1.0 else 0.0
                    ">" -> if (l > r) 1.0 else 0.0
                    ">=" -> if (l >= r) 1.0 else 0.0
                    "==" -> if (abs(l - r) < 1e-6) 1.0 else 0.0
                    "!=" -> if (abs(l - r) >= 1e-6) 1.0 else 0.0
                    "&&" -> if (l != 0.0 && r != 0.0) 1.0 else 0.0
                    "||" -> if (l != 0.0 || r != 0.0) 1.0 else 0.0
                    else -> 0.0
                }
            }
            is ExprNode.Ternary -> if (num(ast.cond) != 0.0) num(ast.yes) else num(ast.no)
            is ExprNode.Member -> {
                val call = ast.receiver as? ExprNode.Call
                if (call != null && call.name.equals("layer", ignoreCase = true) && call.args.isNotEmpty()) {
                    val name = str(call.args[0])
                    val delaySec = call.args.getOrNull(1)?.let(::num) ?: 0.0
                    val sampleMs = ((ctx.timeSec - delaySec) * 1000.0).roundToInt()
                    readLayerProp(ctx.scene, name, ast.prop, sampleMs)
                } else {
                    throw IllegalArgumentException("Unsupported member access '.${ast.prop}'")
                }
            }
            is ExprNode.Call -> {
                val a = ast.args
                fun arg(i: Int, def: Double = 0.0): Double = a.getOrNull(i)?.let(::num) ?: def
                when (ast.name.lowercase()) {
                    "sin" -> sin(arg(0))
                    "cos" -> cos(arg(0))
                    "tan" -> tan(arg(0))
                    "asin" -> asin(arg(0).coerceIn(-1.0, 1.0))
                    "acos" -> acos(arg(0).coerceIn(-1.0, 1.0))
                    "atan" -> atan(arg(0))
                    "atan2" -> atan2(arg(0), arg(1))
                    "abs" -> abs(arg(0))
                    "sqrt" -> sqrt(max(0.0, arg(0)))
                    "pow" -> arg(0).pow(arg(1))
                    "exp" -> exp(arg(0).coerceIn(-40.0, 40.0))
                    "log", "ln" -> ln(max(1e-9, arg(0)))
                    "floor" -> floor(arg(0))
                    "ceil" -> ceil(arg(0))
                    "round" -> round(arg(0))
                    "sign" -> sign(arg(0))
                    "deg" -> Math.toDegrees(arg(0))
                    "rad" -> Math.toRadians(arg(0))
                    "min" -> min(arg(0), arg(1))
                    "max" -> max(arg(0), arg(1))
                    "clamp" -> arg(0).coerceIn(min(arg(1), arg(2)), max(arg(1), arg(2)))
                    "lerp", "mix" -> {
                        val x = arg(0); val y = arg(1); val u = arg(2)
                        x + (y - x) * u
                    }
                    "smoothstep" -> {
                        val e0 = arg(0); val e1 = arg(1); val x = arg(2)
                        val u = if (abs(e1 - e0) < 1e-9) 0.0 else ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
                        u * u * (3.0 - 2.0 * u)
                    }
                    "mod" -> {
                        val m = arg(1, 1.0)
                        if (abs(m) < 1e-9) 0.0 else ((arg(0) % m) + m) % m
                    }
                    "wiggle" -> {
                        val freq = arg(0, 2.0)
                        val amp = arg(1, 10.0)
                        val octaves = arg(2, 2.0).roundToInt().coerceIn(1, 5)
                        val seed = arg(3, (ctx.layer.id xor ctx.target.component.toLong()).toInt().toDouble()).toInt()
                        var sum = 0.0
                        var norm = 0.0
                        var f = freq
                        var weight = 1.0
                        repeat(octaves) { oct ->
                            sum += smoothNoise(ctx.timeSec * f, seed + oct * 97) * weight
                            norm += weight
                            f *= 2.0
                            weight *= 0.5
                        }
                        evalBaseComponent(ctx) + (if (norm > 0) sum / norm else 0.0) * amp
                    }
                    "loopout" -> evalLoopOut(ctx, a.getOrNull(0)?.let(::str) ?: "cycle")
                    "loopin" -> evalLoopIn(ctx, a.getOrNull(0)?.let(::str) ?: "cycle")
                    "bounce" -> {
                        val amp = arg(0, 30.0)
                        val freq = arg(1, 3.0)
                        val decay = arg(2, 2.5)
                        abs(sin(ctx.timeSec * freq * PI)) * amp * exp(-decay * ctx.timeSec)
                    }
                    "inertia" -> evalInertia(ctx, arg(0, 0.15), arg(1, 2.5), arg(2, 4.0))
                    "pulse" -> {
                        val freq = arg(0, 2.0)
                        val duty = arg(1, 0.5).coerceIn(0.01, 0.99)
                        val phase = ((ctx.timeSec * freq) % 1.0 + 1.0) % 1.0
                        if (phase < duty) 1.0 else 0.0
                    }
                    "saw" -> {
                        val freq = arg(0, 1.0)
                        ((ctx.timeSec * freq) % 1.0 + 1.0) % 1.0
                    }
                    "tri" -> {
                        val freq = arg(0, 1.0)
                        val p = ((ctx.timeSec * freq) % 1.0 + 1.0) % 1.0
                        if (p < 0.5) p * 2.0 else 2.0 - p * 2.0
                    }
                    "slider" -> {
                        if (a.isEmpty()) 0.0
                        else if (a[0] is ExprNode.StrLit) {
                            val name = str(a[0])
                            val idx = arg(1, 1.0).roundToInt()
                            val delaySec = arg(2, 0.0)
                            readSliderValue(ctx.scene, name, idx, ((ctx.timeSec - delaySec) * 1000.0).roundToInt())
                        } else {
                            val idx = arg(0, 1.0).roundToInt()
                            val delaySec = arg(1, 0.0)
                            readSliderValue(ctx.scene, null, idx, ((ctx.timeSec - delaySec) * 1000.0).roundToInt())
                        }
                    }
                    "layer" -> {
                        if (a.size < 2) 0.0
                        else {
                            val name = str(a[0])
                            val prop = str(a[1])
                            val delaySec = arg(2, 0.0)
                            readLayerProp(ctx.scene, name, prop, ((ctx.timeSec - delaySec) * 1000.0).roundToInt())
                        }
                    }
                    else -> throw IllegalArgumentException("Unknown function '${ast.name}'")
                }
            }
        }
        return if (result.isFinite()) result else 0.0
    }

    // ----- Scene Integration (Non-Destructive Metadata + Live Slider Links) -----

    fun defaultVectorFor(scene: Scene, ref: PropRef): FloatArray = when {
        ref == PropRef.Location -> floatArrayOf(scene.width / 2f, scene.height / 2f, 0f)
        ref == PropRef.Scale -> floatArrayOf(1f, 1f)
        ref == PropRef.Rotation -> floatArrayOf(0f)
        ref == PropRef.Opacity -> floatArrayOf(1f)
        ref == PropRef.Pivot -> floatArrayOf(0f, 0f, 0f)
        ref == PropRef.Skew || ref == PropRef.Tilt -> floatArrayOf(0f, 0f)
        else -> floatArrayOf(0f)
    }

    private fun refKey(ref: PropRef, component: Int): String = "${ref.kind.name}:${ref.effectIndex}:${ref.name}:$component"

    fun expressionsOf(layer: Layer): List<StoredExpression> = layer.node.children.mapNotNull { n ->
        if (n.name != EXPR_TAG) return@mapNotNull null
        val kind = PropRef.Kind.entries.firstOrNull { it.name.equals(n["kind"], ignoreCase = true) } ?: return@mapNotNull null
        val prop = n["property"] ?: return@mapNotNull null
        val fxIdx = n["effect"]?.toIntOrNull() ?: -1
        val comp = n["component"]?.toIntOrNull() ?: 0
        val formula = n["formula"] ?: return@mapNotNull null
        StoredExpression(PropRef(kind, prop, fxIdx), comp, formula)
    }

    fun expressionFor(layer: Layer, target: NumberRef): String? =
        expressionsOf(layer).firstOrNull { it.ref == target.ref && it.component == target.component }?.formula

    private fun Layer.backupElement(ref: PropRef): XmlNode? =
        node.children.firstOrNull { it.name == EXPR_BACKUP_TAG && it["key"] == "${ref.kind.name}:${ref.effectIndex}:${ref.name}" }?.children?.firstOrNull()

    private fun Layer.ensureExprBackup(ref: PropRef): Layer {
        val key = "${ref.kind.name}:${ref.effectIndex}:${ref.name}"
        if (node.children.any { it.name == EXPR_BACKUP_TAG && it["key"] == key }) return this
        val current = element(ref)
        val backup = XmlNode(EXPR_BACKUP_TAG, mapOf("key" to key), listOfNotNull(current))
        return copy(node = node.copy(children = node.children + backup))
    }

    fun applyExpression(scene: Scene, layerId: Long, target: NumberRef, formula: String): Result<Scene> {
        val ast = runCatching { parse(formula) }.getOrElse { return Result.failure(it) }
        val rawLayer = scene.layer(layerId) ?: return Result.failure(IllegalArgumentException("Layer not found"))
        val layer = rawLayer.ensureExprBackup(target.ref)
        val baseNode = layer.backupElement(target.ref) ?: rawLayer.element(target.ref)
        val defaults = defaultVectorFor(scene, target.ref)
        val fps = scene.fps.coerceIn(10, 120)
        val lengthMs = (layer.endTime - layer.startTime).coerceAtLeast(1)
        val sampleFps = if (lengthMs > 5000) minOf(fps, 30) else fps
        val durationSec = lengthMs / 1000.0
        val frameCount = ((lengthMs.toDouble() * sampleFps) / 1000.0).roundToInt().coerceIn(2, 1800)

        // Read existing non-target components from live element so applying X doesn't erase Y expression!
        val currentElement = rawLayer.element(target.ref)
        val keys = ArrayList<Keyframe>(frameCount + 1)
        for (f in 0..frameCount) {
            val t = (f.toFloat() / frameCount.toFloat()).coerceIn(0f, 1f)
            val ms = layer.startTime + (f * 1000.0 / sampleFps).roundToInt()
            val ctx = ExpressionEvalContext(
                scene = scene,
                layer = rawLayer,
                baseNode = baseNode,
                target = target,
                defaultVector = defaults,
                timeSec = ms / 1000.0,
                localT = t,
                frame = scene.frameAt(ms),
                fps = fps,
                durationSec = durationSec,
            )
            val evaluated = runCatching { evaluate(ast, ctx) }.getOrElse { return Result.failure(it) }
            val vec = floats(currentElement?.valueAt(t), defaults).let { arr ->
                FloatArray(defaults.size) { i -> arr.getOrElse(i) { defaults[i] } }
            }
            val comp = target.component.coerceIn(0, vec.lastIndex)
            vec[comp] = if (target.ref == PropRef.Opacity) evaluated.toFloat().coerceIn(0f, 1f) else evaluated.toFloat()
            keys += Keyframe(t, formatFloats(vec))
        }

        val exprNode = XmlNode(
            EXPR_TAG,
            linkedMapOf(
                "kind" to target.ref.kind.name,
                "property" to target.ref.name,
                "effect" to "${target.ref.effectIndex}",
                "component" to "${target.component}",
                "formula" to formula.trim(),
            ),
        )
        val key = refKey(target.ref, target.component)
        val cleanedChildren = layer.node.children.filterNot {
            it.name == EXPR_TAG && "${it["kind"]}:${it["effect"]}:${it["property"]}:${it["component"]}" == key
        } + exprNode

        val baseElem = layer.element(target.ref) ?: if (target.ref.kind == PropRef.Kind.Effect) {
            val propType = when (defaults.size) { 2 -> "vec2"; 3 -> "vec3"; else -> "float" }
            XmlNode("property", linkedMapOf("name" to target.ref.name, "type" to propType))
        } else {
            XmlNode(target.ref.name)
        }
        val elem = baseElem.withKeyframes(keys)
        // Clear any live ValueLink on this component since expression overrides it
        val updatedLayer = layer.copy(node = layer.node.copy(children = cleanedChildren))
            .withElement(target.ref, elem)
            .withValueLink(target, null)

        return Result.success(scene.update(layerId) { updatedLayer })
    }

    fun removeExpression(scene: Scene, layerId: Long, target: NumberRef): Scene {
        val layer = scene.layer(layerId) ?: return scene
        val key = refKey(target.ref, target.component)
        val remainingExprs = layer.node.children.filterNot {
            it.name == EXPR_TAG && "${it["kind"]}:${it["effect"]}:${it["property"]}:${it["component"]}" == key
        }
        val siblingsOnSameRef = expressionsOf(layer).filter { it.ref == target.ref && it.component != target.component }
        var updated = layer.copy(node = layer.node.copy(children = remainingExprs))
        val backupKey = "${target.ref.kind.name}:${target.ref.effectIndex}:${target.ref.name}"
        val backup = updated.backupElement(target.ref)
        if (backup != null) {
            updated = updated.withElement(target.ref, backup)
        }
        if (siblingsOnSameRef.isEmpty()) {
            updated = updated.copy(node = updated.node.copy(children = updated.node.children.filterNot { it.name == EXPR_BACKUP_TAG && it["key"] == backupKey }))
            return scene.update(layerId) { updated }
        }
        var rebuilt = scene.update(layerId) { updated }
        for (sib in siblingsOnSameRef) {
            rebuilt = applyExpression(rebuilt, layerId, NumberRef(sib.ref, sib.component), sib.formula).getOrDefault(rebuilt)
        }
        return rebuilt
    }

    fun recalculateAll(scene: Scene): Scene {
        var current = scene
        for (layer in scene.layers) {
            for (expr in expressionsOf(layer)) {
                applyExpression(current, layer.id, NumberRef(expr.ref, expr.component), expr.formula).getOrNull()?.let { current = it }
            }
        }
        return current
    }

    fun sliderControlLayers(scene: Scene): List<Pair<Layer, Int>> = scene.layers.mapNotNull { layer ->
        val idx = layer.effects.indexOfFirst { it["id"] == SLIDER_EFFECT_ID }
        if (idx >= 0) layer to idx else null
    }

    fun linkToMasterSlider(
        scene: Scene,
        layerId: Long,
        target: NumberRef,
        sliderLayerId: Long,
        sliderNumber: Int,
        multiply: Float = 1f,
        add: Float = 0f,
        delaySec: Float = 0f,
    ): Scene {
        val sliderLayer = scene.layer(sliderLayerId) ?: return scene
        val fxIdx = sliderLayer.effects.indexOfFirst { it["id"] == SLIDER_EFFECT_ID }
        if (fxIdx < 0) return scene
        val prop = "slider${sliderNumber.coerceIn(1, 4)}"
        val link = ValueLink(
            layer = sliderLayerId,
            source = NumberRef(PropRef(PropRef.Kind.Effect, prop, fxIdx), 0),
            multiply = multiply,
            add = add,
            delay = delaySec,
            fallback = add,
        )
        val fallbackStr = formatFloats(defaultVectorFor(scene, target.ref))
        return scene.withValueLink(layerId, target, link, fallbackStr)
    }

    fun unlinkValue(scene: Scene, layerId: Long, target: NumberRef): Scene =
        scene.withValueLink(layerId, target, null)

    fun activeLink(layer: Layer, target: NumberRef): ValueLink? =
        layer.element(target.ref)?.valueLink(target.component)
}
