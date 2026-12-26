package com.hyper.poster.renderer

import android.graphics.Path

/**
 * Lightweight SVG path command parser (`M/m/L/l/H/h/V/v/C/c/Q/q/Z/z`) for `CAShapeLayer`.
 */
object SvgPathParser {
    private val tokenRegex = Regex("([MmLlHhVvCcQqZz])|([-+]?(?:\\d*\\.\\d+|\\d+)(?:[eE][-+]?\\d+)?)")

    fun parse(data: String): Path {
        val path = Path()
        if (data.isBlank()) return path
        val tokens = tokenRegex.findAll(data).map { it.value }.toList()
        var idx = 0
        var cmd = ' '
        var cx = 0f
        var cy = 0f
        var sx = 0f
        var sy = 0f

        fun nextFloat(): Float {
            if (idx >= tokens.size) return 0f
            return tokens[idx++].toFloatOrNull() ?: 0f
        }

        fun hasNumber(): Boolean =
            idx < tokens.size && tokens[idx].firstOrNull()?.let { !it.isLetter() } == true

        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (tok.length == 1 && tok[0].isLetter()) {
                cmd = tok[0]
                idx++
            }
            when (cmd) {
                'M', 'm' -> {
                    var first = true
                    while (hasNumber()) {
                        val x = nextFloat()
                        val y = nextFloat()
                        if (cmd == 'm') {
                            cx += x; cy += y
                        } else {
                            cx = x; cy = y
                        }
                        if (first) {
                            path.moveTo(cx, cy)
                            sx = cx; sy = cy
                            first = false
                        } else {
                            path.lineTo(cx, cy)
                        }
                    }
                }
                'L', 'l' -> {
                    while (hasNumber()) {
                        val x = nextFloat()
                        val y = nextFloat()
                        if (cmd == 'l') { cx += x; cy += y } else { cx = x; cy = y }
                        path.lineTo(cx, cy)
                    }
                }
                'H', 'h' -> {
                    while (hasNumber()) {
                        val x = nextFloat()
                        cx = if (cmd == 'h') cx + x else x
                        path.lineTo(cx, cy)
                    }
                }
                'V', 'v' -> {
                    while (hasNumber()) {
                        val y = nextFloat()
                        cy = if (cmd == 'v') cy + y else y
                        path.lineTo(cx, cy)
                    }
                }
                'C', 'c' -> {
                    while (hasNumber()) {
                        var x1 = nextFloat(); var y1 = nextFloat()
                        var x2 = nextFloat(); var y2 = nextFloat()
                        var x3 = nextFloat(); var y3 = nextFloat()
                        if (cmd == 'c') {
                            x1 += cx; y1 += cy; x2 += cx; y2 += cy; x3 += cx; y3 += cy
                        }
                        path.cubicTo(x1, y1, x2, y2, x3, y3)
                        cx = x3; cy = y3
                    }
                }
                'Q', 'q' -> {
                    while (hasNumber()) {
                        var x1 = nextFloat(); var y1 = nextFloat()
                        var x2 = nextFloat(); var y2 = nextFloat()
                        if (cmd == 'q') {
                            x1 += cx; y1 += cy; x2 += cx; y2 += cy
                        }
                        path.quadTo(x1, y1, x2, y2)
                        cx = x2; cy = y2
                    }
                }
                'Z', 'z' -> {
                    path.close()
                    cx = sx; cy = sy
                    cmd = ' '
                }
                else -> idx++
            }
        }
        return path
    }
}
