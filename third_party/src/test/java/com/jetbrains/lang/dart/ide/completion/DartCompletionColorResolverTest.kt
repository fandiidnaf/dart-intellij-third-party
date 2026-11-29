/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.ide.completion

import com.google.gson.JsonObject
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionProcess
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.icons.AllIcons
import com.intellij.testFramework.PlatformTestUtil
import com.jetbrains.lang.dart.DartCodeInsightFixtureTestCase
import com.jetbrains.lang.dart.lsp.DartLspCompletionSupport
import org.dartlang.analysis.server.protocol.Location
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.awt.image.BufferedImage

class DartCompletionColorResolverTest : DartCodeInsightFixtureTestCase() {

    fun testResolvesMaterialCupertinoAndCustomColorSwatchesInLspCompletion() {
        val colorsCode = """
            class Color {
              const Color(int value);
              const Color.fromARGB(int a, int r, int g, int b);
              const Color.fromRGBO(int r, int g, int b, double opacity);
              const Color.from({double alpha = 1.0, required double red, required double green, required double blue});
            }
            class MaterialColor extends Color {
              const MaterialColor(int primary, Map<int, Color> swatch) : super(primary);
            }
            class CupertinoDynamicColor extends Color {
              const CupertinoDynamicColor.withBrightness({required Color color, required Color darkColor}) : super(0);
            }
            class Colors {
              static const Color black12 = Color(0x1F000000);
              static const MaterialColor red = MaterialColor(_redPrimaryValue, <int, Color>{
                50: Color(0xFFFFEBEE),
                200: Color(0xFFEF9A9A),
                500: Color(_redPrimaryValue),
              });
              static const int _redPrimaryValue = 0xFFF44336;
              static const Color brandArgb = Color.fromARGB(255, 16, 32, 48);
              static const Color brandRgbo = Color.fromRGBO(10, 20, 30, 0.5);
              static const Color brandFloat = Color.from(alpha: 1.0, red: 1.0, green: 0.0, blue: 0.0);
            }
            class CupertinoColors {
              static const CupertinoDynamicColor activeBlue = systemBlue;
              static const CupertinoDynamicColor systemBlue = CupertinoDynamicColor.withBrightness(
                color: Color(0xFF007AFF),
                darkColor: Color(0xFF0A84FF),
              );
            }
            class RuntimeColors {
              static Color dynamicColor = Color(0xFF112233);
              static Color get computed => Color(0xFF112233);
            }
        """.trimIndent()

        val colorsPsi = myFixture.addFileToProject("colors_defs.dart", colorsCode)
        val mainPsi = myFixture.addFileToProject("main.dart", "import 'colors_defs.dart';\nvoid main() {}\n")
        val support = DartLspCompletionSupport(project)

        fun colorItem(className: String, memberName: String): CompletionItem = CompletionItem(memberName).apply {
            kind = CompletionItemKind.Color
            data = JsonObject().apply {
                addProperty("file", mainPsi.virtualFile.path)
                addProperty("ref", "${colorsPsi.virtualFile.url};$className;$memberName")
            }
        }

        val redIcon = support.getIcon(colorItem("Colors", "red"))
        assertTrue("Expected DartColorIcon for Colors.red, got $redIcon", redIcon is DartColorIcon)
        assertEquals(0xFFF44336.toInt(), (redIcon as DartColorIcon).argb)

        val black12Icon = support.getIcon(colorItem("Colors", "black12"))
        assertTrue(black12Icon is DartColorIcon)
        assertEquals(0x1F000000, (black12Icon as DartColorIcon).argb)

        val argbIcon = support.getIcon(colorItem("Colors", "brandArgb"))
        assertTrue(argbIcon is DartColorIcon)
        assertEquals(0xFF102030.toInt(), (argbIcon as DartColorIcon).argb)

        val rgboIcon = support.getIcon(colorItem("Colors", "brandRgbo"))
        assertTrue(rgboIcon is DartColorIcon)
        assertEquals(0x7F0A141E, (rgboIcon as DartColorIcon).argb)

        val floatIcon = support.getIcon(colorItem("Colors", "brandFloat"))
        assertTrue(floatIcon is DartColorIcon)
        assertEquals(0xFFFF0000.toInt(), (floatIcon as DartColorIcon).argb)

        val cupertinoAliasIcon = support.getIcon(colorItem("CupertinoColors", "activeBlue"))
        assertTrue(cupertinoAliasIcon is DartColorIcon)
        assertEquals(0xFF007AFF.toInt(), (cupertinoAliasIcon as DartColorIcon).argb)

        // Non-const runtime / unresolvable getter falls back to default Colors icon.
        val unresolvable = support.getIcon(colorItem("RuntimeColors", "computed"))
        assertEquals(AllIcons.Actions.Colors, unresolvable)
    }

    fun testResolvesMaterialShadeCompletionAndDasLocation() {
        val colorsCode = """
            class Color { const Color(int value); }
            class MaterialColor extends Color {
              const MaterialColor(int primary, Map<int, Color> swatch) : super(primary);
              Color get shade200 => this;
            }
            class Colors {
              static const MaterialColor red = MaterialColor(_redPrimaryValue, <int, Color>{
                200: Color(0xFFEF9A9A),
              });
              static const int _redPrimaryValue = 0xFFF44336;
            }
        """.trimIndent()
        val colorsPsi = myFixture.addFileToProject("colors_defs.dart", colorsCode)
        val mainCode = """
            import 'colors_defs.dart';
            void main() {
              final c = Colors.red.sh<caret>;
            }
        """.trimIndent()
        val mainPsi = myFixture.configureByText("main.dart", mainCode)
        val caretOffset = myFixture.caretOffset
        val line = mainCode.substring(0, caretOffset).count { it == '\n' }
        val ch = caretOffset - (mainCode.substring(0, caretOffset).lastIndexOf('\n') + 1)
        val editRange = Range(Position(line, ch - 2), Position(line, ch))

        val shadeItem = CompletionItem("shade200").apply {
            kind = CompletionItemKind.Color
            textEdit = Either.forLeft(TextEdit(editRange, "shade200"))
            data = JsonObject().apply {
                addProperty("file", mainPsi.virtualFile.path)
                addProperty("ref", "${colorsPsi.virtualFile.url};MaterialColor;shade200")
            }
        }

        val params = createCompletionParameters(mainPsi, caretOffset)
        val support = DartLspCompletionSupport(project)
        assertNotNull(support.createLookupElement(params, shadeItem))

        // Simulate a newly resolved CompletionItem instance returned by completionItem/resolve.
        val resolvedShadeItem = CompletionItem("shade200").apply {
            kind = CompletionItemKind.Color
            textEdit = Either.forLeft(TextEdit(editRange, "shade200"))
            data = JsonObject().apply {
                addProperty("file", mainPsi.virtualFile.path)
                addProperty("ref", "${colorsPsi.virtualFile.url};MaterialColor;shade200")
            }
        }
        val shadeIcon = support.getIcon(resolvedShadeItem)
        assertTrue("Expected DartColorIcon for Colors.red.shade200, got $shadeIcon", shadeIcon is DartColorIcon)
        assertEquals(0xFFEF9A9A.toInt(), (shadeIcon as DartColorIcon).argb)

        // Verify Legacy DAS location resolution too.
        val redOffset = colorsCode.indexOf("red =")
        val dasArgb = DartCompletionColorResolver.getInstance(project)
            .resolveColorForDasLocation(Location(colorsPsi.virtualFile.path, redOffset, 3, 1, 1, 1, 4), "red")
        assertEquals(0xFFF44336.toInt(), dasArgb)
    }

    fun testDartColorIconPaintsOpaqueAndTranslucentWithoutErrors() {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            DartColorIcon(0xFFF44336.toInt()).paintIcon(null, g, 0, 0)
            DartColorIcon(0x1F000000).paintIcon(null, g, 0, 0)
        } finally {
            g.dispose()
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    fun testParsesRealFlutterMaterialColorsFileIfPresent() {
        val sdkColors = java.io.File("/Users/fandi/fvm/versions/3.50.1/packages/flutter/lib/src/material/colors.dart")
        if (!sdkColors.isFile) return
        val colorsPsi = myFixture.addFileToProject("real_colors.dart", sdkColors.readText())
        val mainPsi = myFixture.addFileToProject("main.dart", "void main() {}\n")
        val support = DartLspCompletionSupport(project)

        fun itemFor(member: String) = CompletionItem(member).apply {
            kind = CompletionItemKind.Color
            data = JsonObject().apply {
                addProperty("file", mainPsi.virtualFile.path)
                addProperty("ref", "${colorsPsi.virtualFile.url};Colors;$member")
            }
        }

        assertEquals(0xFFF44336.toInt(), (support.getIcon(itemFor("red")) as DartColorIcon).argb)
        assertEquals(0xFFFFC107.toInt(), (support.getIcon(itemFor("amber")) as DartColorIcon).argb)
        assertEquals(0xFFFFD740.toInt(), (support.getIcon(itemFor("amberAccent")) as DartColorIcon).argb)
        assertEquals(0x1F000000, (support.getIcon(itemFor("black12")) as DartColorIcon).argb)
        assertEquals(0xFF2196F3.toInt(), (support.getIcon(itemFor("blue")) as DartColorIcon).argb)
    }

    private fun createCompletionParameters(psiFile: com.intellij.psi.PsiFile, offset: Int): CompletionParameters {
        val element = psiFile.findElementAt(offset - 1)!!
        return CompletionParameters(
            element,
            psiFile,
            CompletionType.BASIC,
            offset,
            1,
            myFixture.editor,
            CompletionProcess { false },
        )
    }
}
