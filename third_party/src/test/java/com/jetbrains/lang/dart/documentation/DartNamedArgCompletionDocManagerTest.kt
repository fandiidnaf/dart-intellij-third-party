/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.documentation

import com.intellij.codeInsight.lookup.LookupArranger
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.codeInsight.lookup.LookupManagerListener
import com.intellij.testFramework.PlatformTestUtil
import com.jetbrains.lang.dart.DartCodeInsightFixtureTestCase
import com.jetbrains.lang.dart.ide.documentation.DartNamedArgCompletionDocManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DartNamedArgCompletionDocManagerTest : DartCodeInsightFixtureTestCase() {

    fun testSecondaryPopupResolvesDocDuringValueCompletionAndSkipsUndocumented() {
        val code = """
            class A {
              /// this is a doc
              /// ```dart
              /// void demo() {}
              /// ```
              final String a;
              final String b;

              new({required this.a, this.b = ''});
            }

            void main() {
              final myVal = '';
              A(a:      );
              A(a: my);
              A(b:   );
            }
        """.trimIndent()
        myFixture.configureByText("main.dart", code)

        val manager = DartNamedArgCompletionDocManager(project)
        val conn = project.messageBus.connect(testRootDisposable)
        conn.subscribe(LookupManagerListener.TOPIC, manager)

        fun triggerLookupAndAwait(caretOffset: Int): DartNamedArgCompletionDocManager.ParamDocResult? {
            val latch = CountDownLatch(1)
            val captured = AtomicReference<DartNamedArgCompletionDocManager.ParamDocResult?>()
            manager.onResolvedForTesting = { res ->
                captured.set(res)
                latch.countDown()
            }
            myFixture.editor.caretModel.moveToOffset(caretOffset)
            val completionArranger = object : LookupArranger.DefaultArranger() {
                override fun isCompletion(): Boolean = true
            }
            LookupManager.getInstance(project).showLookup(
                myFixture.editor,
                arrayOf(LookupElementBuilder.create("myVal")),
                "",
                completionArranger,
            )
            val deadline = System.currentTimeMillis() + 5_000
            while (latch.count > 0 && System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(20)
            }
            assertEquals("Timed out waiting for secondary param doc resolution", 0L, latch.count)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            return captured.get()
        }

        // 1. Inside `A(a:      |)` -> resolves parameter `a` doc
        val wsOffset = code.indexOf("A(a:      );") + "A(a:      ".length
        val wsResult = triggerLookupAndAwait(wsOffset)
        assertNotNull("Expected param doc in whitespace after ':'", wsResult)
        assertEquals("a", wsResult!!.paramName)
        assertTrue("Expected doc text, got: ${wsResult.html}", wsResult.html.contains("this is a doc"))
        assertNotNull(manager.currentDisplayedParam)

        // Closing lookup clears currentDisplayedParam
        LookupManager.getInstance(project).hideActiveLookup()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertNull(manager.currentDisplayedParam)

        // 2. Inside `A(a: my|)` -> still resolves parameter `a` doc while typing value
        val typingOffset = code.indexOf("A(a: my);") + "A(a: my".length
        val typingResult = triggerLookupAndAwait(typingOffset)
        assertNotNull("Expected param doc while typing value expression", typingResult)
        assertEquals("a", typingResult!!.paramName)
        assertTrue(typingResult.html.contains("this is a doc"))
        LookupManager.getInstance(project).hideActiveLookup()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        // 3. Inside `A(b:   |)` where `b` has no `///` doc -> suppressed (null)
        val noDocOffset = code.indexOf("A(b:   );") + "A(b:   ".length
        val noDocResult = triggerLookupAndAwait(noDocOffset)
        assertNull("Undocumented parameter must not trigger secondary popup", noDocResult)
        assertNull(manager.currentDisplayedParam)
        LookupManager.getInstance(project).hideActiveLookup()
    }
}
