/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.ide.completion

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBCachingScalableIcon
import com.jetbrains.lang.dart.analyzer.getDartFileInfo
import com.jetbrains.lang.dart.psi.DartClass
import com.jetbrains.lang.dart.psi.DartExpression
import com.jetbrains.lang.dart.psi.DartImportStatement
import com.jetbrains.lang.dart.psi.DartReferenceExpression
import com.jetbrains.lang.dart.psi.DartVarAccessDeclaration
import com.jetbrains.lang.dart.psi.DartVarDeclarationList
import com.jetbrains.lang.dart.util.DartResolveUtil
import com.jetbrains.lang.dart.util.DartUrlResolver
import org.dartlang.analysis.server.protocol.Location as DasLocation
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.Range
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

/**
 * Renders a crisp 16x16 (HiDPI-scaled) color swatch icon for Flutter/Dart color completion items,
 * including a checkerboard background for translucent/transparent colors (`alpha < 255`).
 */
class DartColorIcon(val argb: Int) : JBCachingScalableIcon<DartColorIcon>() {

    private constructor(other: DartColorIcon) : this(other.argb) {
        updateScaleContext(other.scaleContext)
    }

    override fun copy(): DartColorIcon = DartColorIcon(this)

    override fun getIconWidth(): Int = JBUIScale.scale(16)

    override fun getIconHeight(): Int = JBUIScale.scale(16)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val swatchSize = JBUIScale.scale(12).coerceAtLeast(6)
            val ox = x + (iconWidth - swatchSize) / 2
            val oy = y + (iconHeight - swatchSize) / 2
            val arc = JBUIScale.scale(2)

            val alpha = (argb ushr 24) and 0xFF
            if (alpha < 255) {
                val oldClip = g2.clip
                g2.clipRect(ox, oy, swatchSize, swatchSize)
                val cell = (swatchSize / 3).coerceAtLeast(3)
                var row = 0
                var cy = oy
                while (cy < oy + swatchSize) {
                    var col = 0
                    var cx = ox
                    while (cx < ox + swatchSize) {
                        g2.color = if ((row + col) % 2 == 0) CHECKER_LIGHT else CHECKER_DARK
                        g2.fillRect(cx, cy, cell, cell)
                        cx += cell
                        col++
                    }
                    cy += cell
                    row++
                }
                g2.clip = oldClip
            }

            @Suppress("UseJBColor")
            g2.color = Color(argb, true)
            if (alpha < 255) {
                g2.fillRect(ox, oy, swatchSize, swatchSize)
            } else {
                g2.fillRoundRect(ox, oy, swatchSize, swatchSize, arc, arc)
            }

            g2.color = SWATCH_BORDER
            if (alpha < 255) {
                g2.drawRect(ox, oy, swatchSize - 1, swatchSize - 1)
            } else {
                g2.drawRoundRect(ox, oy, swatchSize - 1, swatchSize - 1, arc, arc)
            }
        } finally {
            g2.dispose()
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DartColorIcon) return false
        return argb == other.argb && scale == other.scale
    }

    override fun hashCode(): Int = 31 * argb + scale.hashCode()

    companion object {
        @Suppress("UseJBColor")
        private val CHECKER_LIGHT = Color(0xD8, 0xD8, 0xD8)
        @Suppress("UseJBColor")
        private val CHECKER_DARK = Color(0x98, 0x98, 0x98)
        private val SWATCH_BORDER = JBColor(Color(0, 0, 0, 70), Color(255, 255, 255, 70))
    }
}

/**
 * Dynamically resolves constant Dart/Flutter color values (`Colors.*`, `CupertinoColors.*`,
 * `MaterialColor.shade*`, and user-defined `const Color(...)` fields/variables) from Dart PSI
 * with per-file `(path, modificationStamp)` caching.
 */
@Service(Service.Level.PROJECT)
class DartCompletionColorResolver(private val project: Project) {

    private data class FileColorTable(
        val modStamp: Long,
        val colors: Map<String, Int>,
        val shades: Map<String, Map<Int, Int>>,
    )

    private data class ShadeCacheKey(
        val filePath: String,
        val label: String,
        val range: Range?,
    )

    private val fileCache = ConcurrentHashMap<String, FileColorTable>()
    private val resolvedUriCache = ConcurrentHashMap<String, VirtualFile>()
    private val shadeCache: MutableMap<ShadeCacheKey, Int> = Collections.synchronizedMap(
        object : LinkedHashMap<ShadeCacheKey, Int>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ShadeCacheKey, Int>?): Boolean = size > 256
        }
    )

    companion object {
        private val GSON = Gson()
        private val SHADE_REGEX = Regex("^shade(\\d+)$")
        private val COLOR_TYPE_NAMES = setOf(
            "Color",
            "MaterialColor",
            "MaterialAccentColor",
            "CupertinoDynamicColor",
        )
        private val INT_LITERAL_REGEX = Regex("^(0[xX][0-9a-fA-F_]+|[0-9][0-9_]*)$")

        @JvmStatic
        fun getInstance(project: Project): DartCompletionColorResolver =
            project.getService(DartCompletionColorResolver::class.java)

        @JvmStatic
        fun isColorTypeName(typeName: String?): Boolean {
            if (typeName.isNullOrBlank()) return false
            val base = typeName.trim().removeSuffix("?").substringAfterLast('.')
            return base in COLOR_TYPE_NAMES
        }
    }

    fun isColorCompletionItem(item: CompletionItem): Boolean {
        if (item.kind == CompletionItemKind.Color) return true
        return isColorTypeName(item.detail) || isColorTypeName(item.labelDetails?.detail)
    }

    fun registerShadeContext(parameters: CompletionParameters, item: CompletionItem) {
        if (!isColorCompletionItem(item)) return
        val label = item.label?.trim() ?: return
        val shadeMatch = SHADE_REGEX.matchEntire(label) ?: return
        val shadeKey = shadeMatch.groupValues[1].toIntOrNull() ?: return

        val psiFile = parameters.originalFile
        val vFile = psiFile.virtualFile ?: return
        val argb = ReadAction.compute<Int?, RuntimeException> {
            resolveShadeColorAtCaret(psiFile, parameters.offset, shadeKey)
        } ?: return

        val range = item.textEdit?.map({ it.range }, { it.insert })
        shadeCache[ShadeCacheKey(vFile.path, label, range)] = argb
    }

    fun resolveColorForCompletionItem(item: CompletionItem): Int? {
        if (!isColorCompletionItem(item)) return null
        val dataObj = toJsonObject(item.data)
        val filePath = dataObj?.get("file")?.takeIf { it.isJsonPrimitive }?.asString
        val label = item.label?.trim()

        if (filePath != null && label != null && SHADE_REGEX.matches(label)) {
            val range = item.textEdit?.map({ it.range }, { it.insert })
            shadeCache[ShadeCacheKey(filePath, label, range)]?.let { return it }
            shadeCache[ShadeCacheKey(filePath, label, null)]?.let { return it }
        }

        val ref = dataObj?.get("ref")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val parts = ref.split(';')
        if (parts.size < 2) return null

        val libraryUri = parts[0]
        val memberKey = when (parts.size) {
            2 -> parts[1]
            else -> "${parts[1]}.${parts[2]}"
        }

        val baseFile = filePath?.let { resolveVirtualFile(it) }
        val targetFile = resolveDartLibraryFile(libraryUri, baseFile) ?: return null
        val table = getOrBuildFileColorTable(targetFile) ?: return null
        return table.colors[memberKey]
    }

    fun resolveColorForDasLocation(location: DasLocation?, memberName: String?): Int? {
        val filePath = location?.file ?: return null
        val vFile = resolveVirtualFile(filePath) ?: return null
        val table = getOrBuildFileColorTable(vFile) ?: return null
        val convertedOffset = com.jetbrains.lang.dart.analyzer.DartAnalysisServerService
            .getInstance(project)
            .getConvertedOffset(vFile, location.offset)

        val memberKey = ReadAction.compute<String?, RuntimeException> {
            val psiFile = PsiManager.getInstance(project).findFile(vFile) ?: return@compute null
            val el = psiFile.findElementAt(convertedOffset)
            val cls = PsiTreeUtil.getParentOfType(el, DartClass::class.java, false)?.name
            val name = memberName?.takeIf { it.isNotBlank() } ?: return@compute null
            if (cls != null) "$cls.$name" else name
        } ?: return null

        return table.colors[memberKey]
    }

    private fun resolveShadeColorAtCaret(psiFile: PsiFile, offset: Int, shadeKey: Int): Int? {
        val docText = psiFile.text
        val dotPos = findDotBeforeCaret(docText, offset) ?: return null
        val elBeforeDot = if (dotPos > 0) psiFile.findElementAt(dotPos - 1) else null
        val innerRef = PsiTreeUtil.getParentOfType(elBeforeDot, DartReferenceExpression::class.java, false)
            ?: return null
        var receiverRef: DartReferenceExpression = innerRef
        while (receiverRef.parent is DartReferenceExpression && receiverRef.parent.textRange.endOffset <= dotPos) {
            receiverRef = receiverRef.parent as DartReferenceExpression
        }

        // 1. Try direct PSI resolution first (covers project files and analyzed references).
        val resolvedTarget = innerRef.resolve() ?: receiverRef.resolve()
        if (resolvedTarget != null) {
            val targetFile = resolvedTarget.containingFile?.virtualFile
            if (targetFile != null) {
                val cls = PsiTreeUtil.getParentOfType(resolvedTarget, DartClass::class.java, false)?.name
                val name = resolvedTarget.text?.trim()
                if (!name.isNullOrEmpty()) {
                    val key = if (cls != null) "$cls.$name" else name
                    getOrBuildFileColorTable(targetFile)?.shades?.get(key)?.get(shadeKey)?.let { return it }
                }
            }
        }

        // 2. Fall back to scanning receiver text (e.g. `Colors.red`) across current file & imports.
        val receiverText = receiverRef.text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val currentVFile = psiFile.virtualFile ?: return null
        getOrBuildFileColorTable(currentVFile)?.shades?.get(receiverText)?.get(shadeKey)?.let { return it }

        if (!receiverText.contains('.')) return null
        val imports = PsiTreeUtil.findChildrenOfType(psiFile, DartImportStatement::class.java)
        for (imp in imports) {
            val importUri = imp.uriString.takeIf { it.isNotBlank() } ?: continue
            val importedFile = resolveDartLibraryFile(importUri, currentVFile) ?: continue
            getOrBuildFileColorTable(importedFile)?.shades?.get(receiverText)?.get(shadeKey)?.let { return it }
            // Follow `export` directives in barrel libraries such as `package:flutter/material.dart`.
            resolveShadeInExports(importedFile, receiverText, shadeKey, mutableSetOf())?.let { return it }
        }
        return null
    }

    private fun resolveShadeInExports(
        barrelFile: VirtualFile,
        memberKey: String,
        shadeKey: Int,
        visited: MutableSet<String>,
    ): Int? {
        if (!visited.add(barrelFile.path) || visited.size > 40) return null
        val psiFile = PsiManager.getInstance(project).findFile(barrelFile) ?: return null
        val exports = PsiTreeUtil.findChildrenOfType(psiFile, com.jetbrains.lang.dart.psi.DartExportStatement::class.java)
        for (exp in exports) {
            val uri = exp.uriString.takeIf { it.isNotBlank() } ?: continue
            if (!uri.contains("color", ignoreCase = true) && !uri.contains("material", ignoreCase = true)) continue
            val target = resolveDartLibraryFile(uri, barrelFile) ?: continue
            getOrBuildFileColorTable(target)?.shades?.get(memberKey)?.get(shadeKey)?.let { return it }
        }
        return null
    }

    private fun findDotBeforeCaret(text: CharSequence, offset: Int): Int? {
        var i = (offset - 1).coerceAtMost(text.length - 1)
        while (i >= 0 && (Character.isJavaIdentifierPart(text[i]))) {
            i--
        }
        while (i >= 0 && text[i].isWhitespace()) {
            i--
        }
        return if (i >= 0 && text[i] == '.') i else null
    }

    private fun getOrBuildFileColorTable(vFile: VirtualFile): FileColorTable? {
        val modStamp = vFile.modificationStamp
        val cached = fileCache[vFile.path]
        if (cached != null && cached.modStamp == modStamp) {
            return cached
        }
        val built = ReadAction.compute<FileColorTable?, RuntimeException> {
            if (!vFile.isValid || project.isDisposed) return@compute null
            val psiFile = PsiManager.getInstance(project).findFile(vFile) ?: return@compute null
            parseFileColorTable(psiFile, modStamp)
        } ?: return null
        fileCache[vFile.path] = built
        return built
    }

    private fun parseFileColorTable(psiFile: PsiFile, modStamp: Long): FileColorTable {
        val rawInits = LinkedHashMap<String, Pair<String, String?>>() // key -> (exprText, className?)
        val intConstants = HashMap<String, Long>()

        fun collectVarList(varList: DartVarDeclarationList, className: String?) {
            val access = varList.varAccessDeclaration
            val firstName = access.componentName.name
            val firstInit = varList.varInit?.expression?.text
            if (firstName != null && firstInit != null) {
                val key = if (className != null) "$className.$firstName" else firstName
                rawInits[key] = firstInit to className
                parseIntLiteral(firstInit)?.let { intConstants[key] = it }
            }
            for (part in varList.varDeclarationListPartList) {
                val partName = part.componentName.name ?: continue
                val partInit = part.varInit?.expression?.text ?: continue
                val key = if (className != null) "$className.$partName" else partName
                rawInits[key] = partInit to className
                parseIntLiteral(partInit)?.let { intConstants[key] = it }
            }
        }

        for (child in psiFile.children) {
            when (child) {
                is DartVarDeclarationList -> collectVarList(child, null)
                is DartClass -> {
                    val className = child.name ?: continue
                    val body = DartResolveUtil.getBody(child) ?: continue
                    val varLists = PsiTreeUtil.getChildrenOfType(body, DartVarDeclarationList::class.java) ?: continue
                    for (vl in varLists) {
                        collectVarList(vl, className)
                    }
                }
            }
        }

        val colors = HashMap<String, Int>()
        val shades = HashMap<String, Map<Int, Int>>()
        val pendingAliases = ArrayList<Triple<String, String, String?>>()

        for ((key, pair) in rawInits) {
            val (exprText, className) = pair
            val parsed = parseColorExpression(exprText, className, intConstants, colors, shades)
            if (parsed != null) {
                colors[key] = parsed.first
                if (parsed.second.isNotEmpty()) {
                    shades[key] = parsed.second
                }
            } else {
                pendingAliases.add(Triple(key, exprText.trim(), className))
            }
        }

        // Second pass for forward-referenced color constants & intra-file aliases (e.g. `activeBlue = systemBlue`).
        repeat(2) {
            for ((key, targetExpr, className) in pendingAliases) {
                if (key in colors) continue
                val parsed = parseColorExpression(targetExpr, className, intConstants, colors, shades)
                if (parsed != null) {
                    colors[key] = parsed.first
                    if (parsed.second.isNotEmpty()) shades[key] = parsed.second
                    continue
                }
                val candidateKey = if (!targetExpr.contains('.') && className != null) "$className.$targetExpr" else targetExpr
                colors[candidateKey]?.let { resolved ->
                    colors[key] = resolved
                    shades[candidateKey]?.let { s -> shades[key] = s }
                }
            }
        }

        return FileColorTable(modStamp, colors, shades)
    }

    private fun parseColorExpression(
        rawExpr: String,
        className: String?,
        intConstants: Map<String, Long>,
        resolvedColors: Map<String, Int>,
        resolvedShades: Map<String, Map<Int, Int>>,
    ): Pair<Int, Map<Int, Int>>? {
        val expr = rawExpr.trim().removePrefix("const ").trim()

        if (expr.startsWith("Color.fromARGB(") && expr.endsWith(")")) {
            val args = splitTopLevelArgs(expr.substring("Color.fromARGB(".length, expr.length - 1))
            if (args.size == 4) {
                val a = resolveIntArg(args[0], className, intConstants)?.toInt() ?: return null
                val r = resolveIntArg(args[1], className, intConstants)?.toInt() ?: return null
                val g = resolveIntArg(args[2], className, intConstants)?.toInt() ?: return null
                val b = resolveIntArg(args[3], className, intConstants)?.toInt() ?: return null
                return packArgb(a, r, g, b) to emptyMap()
            }
            return null
        }

        if (expr.startsWith("Color.fromRGBO(") && expr.endsWith(")")) {
            val args = splitTopLevelArgs(expr.substring("Color.fromRGBO(".length, expr.length - 1))
            if (args.size == 4) {
                val r = resolveIntArg(args[0], className, intConstants)?.toInt() ?: return null
                val g = resolveIntArg(args[1], className, intConstants)?.toInt() ?: return null
                val b = resolveIntArg(args[2], className, intConstants)?.toInt() ?: return null
                val opacity = args[3].trim().toDoubleOrNull() ?: return null
                val a = (opacity.coerceIn(0.0, 1.0) * 255.0).toInt()
                return packArgb(a, r, g, b) to emptyMap()
            }
            return null
        }

        if (expr.startsWith("Color.from(") && expr.endsWith(")")) {
            val args = splitTopLevelArgs(expr.substring("Color.from(".length, expr.length - 1))
            var alpha = 1.0
            var red: Double? = null
            var green: Double? = null
            var blue: Double? = null
            for (arg in args) {
                val idx = arg.indexOf(':')
                if (idx <= 0) continue
                val name = arg.substring(0, idx).trim()
                val value = arg.substring(idx + 1).trim().toDoubleOrNull() ?: continue
                when (name) {
                    "alpha" -> alpha = value
                    "red" -> red = value
                    "green" -> green = value
                    "blue" -> blue = value
                }
            }
            if (red != null && green != null && blue != null) {
                val a = (alpha.coerceIn(0.0, 1.0) * 255.0).toInt()
                val r = (red.coerceIn(0.0, 1.0) * 255.0).toInt()
                val g = (green.coerceIn(0.0, 1.0) * 255.0).toInt()
                val b = (blue.coerceIn(0.0, 1.0) * 255.0).toInt()
                return packArgb(a, r, g, b) to emptyMap()
            }
            return null
        }

        if (expr.startsWith("Color(") && expr.endsWith(")")) {
            val inner = expr.substring("Color(".length, expr.length - 1)
            val arg = splitTopLevelArgs(inner).firstOrNull() ?: return null
            val intVal = resolveIntArg(arg, className, intConstants) ?: return null
            return intVal.toInt() to emptyMap()
        }

        if ((expr.startsWith("MaterialColor(") || expr.startsWith("MaterialAccentColor(")) && expr.endsWith(")")) {
            val openParen = expr.indexOf('(')
            val args = splitTopLevelArgs(expr.substring(openParen + 1, expr.length - 1))
            if (args.isNotEmpty()) {
                val primary = resolveIntArg(args[0], className, intConstants)?.toInt() ?: return null
                val shadeMap = if (args.size >= 2) parseShadeMap(args[1], className, intConstants, resolvedColors) else emptyMap()
                return primary to shadeMap
            }
            return null
        }

        if (expr.startsWith("CupertinoDynamicColor")) {
            val openParen = expr.indexOf('(')
            val closeParen = expr.lastIndexOf(')')
            if (openParen > 0 && closeParen > openParen) {
                val args = splitTopLevelArgs(expr.substring(openParen + 1, closeParen))
                for (arg in args) {
                    val colonIdx = arg.indexOf(':')
                    if (colonIdx > 0 && arg.substring(0, colonIdx).trim() == "color") {
                        val colorExpr = arg.substring(colonIdx + 1).trim()
                        val resolved = parseColorExpression(colorExpr, className, intConstants, resolvedColors, resolvedShades)
                        if (resolved != null) return resolved
                        val aliasKey = if (!colorExpr.contains('.') && className != null) "$className.$colorExpr" else colorExpr
                        resolvedColors[aliasKey]?.let { return it to emptyMap() }
                    }
                }
            }
        }

        return null
    }

    private fun parseShadeMap(
        rawMapExpr: String,
        className: String?,
        intConstants: Map<String, Long>,
        resolvedColors: Map<String, Int>,
    ): Map<Int, Int> {
        val braceStart = rawMapExpr.indexOf('{')
        val braceEnd = rawMapExpr.lastIndexOf('}')
        if (braceStart < 0 || braceEnd <= braceStart) return emptyMap()
        val entries = splitTopLevelArgs(rawMapExpr.substring(braceStart + 1, braceEnd))
        val shades = HashMap<Int, Int>()
        for (entry in entries) {
            val colon = entry.indexOf(':')
            if (colon <= 0) continue
            val shadeIndex = entry.substring(0, colon).trim().toIntOrNull() ?: continue
            val valExpr = entry.substring(colon + 1).trim()
            val argb = parseColorExpression(valExpr, className, intConstants, resolvedColors, emptyMap())?.first
                ?: resolvedColors[if (!valExpr.contains('.') && className != null) "$className.$valExpr" else valExpr]
            if (argb != null) {
                shades[shadeIndex] = argb
            }
        }
        return shades
    }

    private fun resolveIntArg(arg: String, className: String?, intConstants: Map<String, Long>): Long? {
        val trimmed = arg.trim()
        parseIntLiteral(trimmed)?.let { return it }
        val key = if (!trimmed.contains('.') && className != null) "$className.$trimmed" else trimmed
        return intConstants[key] ?: intConstants[trimmed]
    }

    private fun parseIntLiteral(text: String): Long? {
        val trimmed = text.trim()
        if (!INT_LITERAL_REGEX.matches(trimmed)) return null
        val cleaned = trimmed.replace("_", "")
        return runCatching {
            if (cleaned.startsWith("0x", ignoreCase = true)) {
                java.lang.Long.parseUnsignedLong(cleaned.substring(2), 16)
            } else {
                cleaned.toLong()
            }
        }.getOrNull()
    }

    private fun packArgb(a: Int, r: Int, g: Int, b: Int): Int {
        return ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }

    private fun splitTopLevelArgs(text: String): List<String> {
        val result = ArrayList<String>()
        var paren = 0
        var brace = 0
        var bracket = 0
        var angle = 0
        var inSingle = false
        var inDouble = false
        var start = 0

        for (i in text.indices) {
            val c = text[i]
            val prev = if (i > 0) text[i - 1] else '\u0000'
            if (c == '\'' && !inDouble && prev != '\\') inSingle = !inSingle
            else if (c == '"' && !inSingle && prev != '\\') inDouble = !inDouble
            else if (!inSingle && !inDouble) {
                when (c) {
                    '(' -> paren++
                    ')' -> paren = (paren - 1).coerceAtLeast(0)
                    '{' -> brace++
                    '}' -> brace = (brace - 1).coerceAtLeast(0)
                    '[' -> bracket++
                    ']' -> bracket = (bracket - 1).coerceAtLeast(0)
                    '<' -> angle++
                    '>' -> angle = (angle - 1).coerceAtLeast(0)
                    ',' -> if (paren == 0 && brace == 0 && bracket == 0 && angle == 0) {
                        result.add(text.substring(start, i))
                        start = i + 1
                    }
                }
            }
        }
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) {
            result.add(tail)
        }
        return result
    }

    private fun resolveDartLibraryFile(libraryUri: String, baseFile: VirtualFile?): VirtualFile? {
        if (libraryUri.startsWith("file:") || libraryUri.startsWith("temp:") || libraryUri.startsWith("/")) {
            return resolveVirtualFile(libraryUri)
        }
        if (!libraryUri.contains(":")) {
            baseFile?.parent?.findFileByRelativePath(libraryUri)?.let { return it }
        }
        val cacheKey = "${baseFile?.parent?.path.orEmpty()}|$libraryUri"
        resolvedUriCache[cacheKey]?.takeIf { it.isValid }?.let { return it }

        val contextFile = baseFile ?: project.guessProjectDir() ?: return null
        val resolved = ReadAction.compute<VirtualFile?, RuntimeException> {
            DartUrlResolver.getInstance(project, contextFile).findFileByDartUrl(libraryUri)
        }
        if (resolved != null) {
            resolvedUriCache[cacheKey] = resolved
        }
        return resolved
    }

    private fun resolveVirtualFile(filePathOrUri: String): VirtualFile? {
        getDartFileInfo(project, filePathOrUri).findFile()?.let { return it }
        val vfs = VirtualFileManager.getInstance()
        vfs.findFileByUrl(filePathOrUri)?.let { return it }
        if (!filePathOrUri.contains("://")) {
            vfs.findFileByUrl("file://$filePathOrUri")?.let { return it }
            vfs.findFileByUrl("temp://$filePathOrUri")?.let { return it }
        }
        return null
    }

    private fun toJsonObject(data: Any?): JsonObject? = when (data) {
        is JsonObject -> data
        is Map<*, *> -> runCatching { GSON.toJsonTree(data).asJsonObject }.getOrNull()
        else -> null
    }
}
