/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.ide.documentation

import com.intellij.codeInsight.lookup.Lookup
import com.intellij.codeInsight.lookup.LookupEvent
import com.intellij.codeInsight.lookup.LookupListener
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.codeInsight.lookup.LookupManagerListener
import com.intellij.lang.documentation.ide.IdeDocumentationTargetProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.Disposer
import com.intellij.platform.backend.documentation.AsyncDocumentation
import com.intellij.platform.backend.documentation.DocumentationData
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.ui.ScreenUtil
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBHtmlPane
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.jetbrains.lang.dart.DartLanguage
import com.jetbrains.lang.dart.logging.PluginLogger
import kotlinx.coroutines.runBlocking
import org.jetbrains.annotations.VisibleForTesting
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Point
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Displays a secondary non-focusable parameter documentation popup above the active caret
 * while a completion [Lookup] is open inside a Dart named-argument value position
 * (e.g. `A(a:|)`, `A(a:   |)`, `A(a: my|)`), provided the parameter has `///` doc comments.
 */
class DartNamedArgCompletionDocManager(private val project: Project) : LookupManagerListener {

    companion object {
        private val logger: Logger = PluginLogger.createLogger(DartNamedArgCompletionDocManager::class.java)
        private const val MIN_POPUP_WIDTH = 260
        private const val MAX_POPUP_WIDTH = 540
        private const val MIN_POPUP_HEIGHT = 72
        private const val MAX_POPUP_HEIGHT = 240
    }

    data class ParamDocResult(
        val paramName: String,
        val paramStartOffset: Int,
        val html: String,
    )

    private data class ParamLookupTarget(
        val paramName: String,
        val paramStartOffset: Int,
    )

    private val requestSeq = AtomicLong(0)

    @Volatile
    private var activeLookup: Lookup? = null

    @Volatile
    private var activeLookupListener: LookupListener? = null

    @Volatile
    private var activeCaretListener: CaretListener? = null

    @Volatile
    private var activeEditor: Editor? = null

    @Volatile
    internal var currentPopup: JBPopup? = null
        private set

    @Volatile
    @VisibleForTesting
    var currentDisplayedParam: ParamDocResult? = null
        private set

    // Overridable in tests to inspect resolved doc without requiring a full Swing frame.
    @VisibleForTesting
    var onResolvedForTesting: ((ParamDocResult?) -> Unit)? = null

    override fun activeLookupChanged(oldLookup: Lookup?, newLookup: Lookup?) {
        detachFromLookup(oldLookup)
        if (newLookup == null || !newLookup.isCompletion || project.isDisposed) {
            return
        }

        val editor = newLookup.editor
        if (editor.isDisposed) return

        val psiFile = ReadAction.compute<PsiFile?, RuntimeException> {
            newLookup.psiFile?.takeIf { it.isValid && it.language == DartLanguage.INSTANCE }
                ?: PsiDocumentManager.getInstance(project).getPsiFile(editor.document)
                    ?.takeIf { it.isValid && it.language == DartLanguage.INSTANCE }
        } ?: return

        activeLookup = newLookup
        activeEditor = editor

        val lookupListener = object : LookupListener {
            override fun lookupShown(event: LookupEvent) {
                scheduleRefresh(newLookup, editor, psiFile)
            }

            override fun itemSelected(event: LookupEvent) {
                detachFromLookup(newLookup)
            }

            override fun lookupCanceled(event: LookupEvent) {
                detachFromLookup(newLookup)
            }
        }
        val caretListener = object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) {
                if (LookupManager.getActiveLookup(editor) !== newLookup) {
                    detachFromLookup(newLookup)
                    return
                }
                scheduleRefresh(newLookup, editor, psiFile)
            }
        }

        activeLookupListener = lookupListener
        activeCaretListener = caretListener
        newLookup.addLookupListener(lookupListener)
        editor.caretModel.addCaretListener(caretListener)

        scheduleRefresh(newLookup, editor, psiFile)
    }

    private fun detachFromLookup(lookup: Lookup?) {
        requestSeq.incrementAndGet()
        if (lookup != null && activeLookupListener != null) {
            runCatching { lookup.removeLookupListener(activeLookupListener!!) }
        }
        val editor = activeEditor
        val caretListener = activeCaretListener
        if (editor != null && caretListener != null && !editor.isDisposed) {
            runCatching { editor.caretModel.removeCaretListener(caretListener) }
        }
        if (lookup == null || lookup === activeLookup) {
            activeLookup = null
            activeLookupListener = null
            activeCaretListener = null
            activeEditor = null
        }
        hidePopupOnEdt()
    }

    private fun scheduleRefresh(lookup: Lookup, editor: Editor, psiFile: PsiFile) {
        val seq = requestSeq.incrementAndGet()
        val psiDocManager = PsiDocumentManager.getInstance(project)
        val runCommitted = Runnable {
            if (seq != requestSeq.get() || project.isDisposed || editor.isDisposed) return@Runnable
            if (LookupManager.getActiveLookup(editor) !== lookup) {
                detachFromLookup(lookup)
                return@Runnable
            }
            val caretOffset = editor.caretModel.offset
            val committedPsiFile = psiDocManager.getPsiFile(editor.document) ?: psiFile

            AppExecutorUtil.getAppExecutorService().execute {
                if (seq != requestSeq.get() || project.isDisposed || editor.isDisposed) return@execute

                val result = runCatching {
                    resolveNamedArgDocHtml(editor, committedPsiFile, caretOffset)
                }.onFailure { e ->
                    logger.warn("Failed to resolve named-argument doc for secondary popup", e)
                }.getOrNull()

                if (seq != requestSeq.get() || project.isDisposed || editor.isDisposed) return@execute

                onResolvedForTesting?.invoke(result)

                ApplicationManager.getApplication().invokeLater({
                    if (seq != requestSeq.get() || project.isDisposed || editor.isDisposed) return@invokeLater
                    if (LookupManager.getActiveLookup(editor) !== lookup) {
                        detachFromLookup(lookup)
                        return@invokeLater
                    }
                    if (result == null) {
                        hidePopup()
                    } else {
                        showOrUpdatePopup(lookup, editor, result)
                    }
                }, ModalityState.any())
            }
        }
        if (psiDocManager.isCommitted(editor.document)) {
            runCommitted.run()
        } else {
            psiDocManager.performWhenAllCommitted(runCommitted)
        }
    }

    @VisibleForTesting
    fun resolveNamedArgDocHtml(editor: Editor, psiFile: PsiFile, caretOffset: Int): ParamDocResult? {
        val target = ReadAction.compute<ParamLookupTarget?, RuntimeException> {
            if (!psiFile.isValid || project.isDisposed) return@compute null
            val paramRef = DartDocUtil.findEnclosingNamedArgAfterColon(psiFile, caretOffset) ?: return@compute null
            val paramName = paramRef.text?.trim()?.takeIf { it.isNotEmpty() } ?: return@compute null
            ParamLookupTarget(paramName, paramRef.textRange.startOffset)
        } ?: return null

        val targets = ReadAction.compute<List<com.intellij.platform.backend.documentation.DocumentationTarget>, RuntimeException> {
            if (!psiFile.isValid || project.isDisposed) emptyList()
            else IdeDocumentationTargetProvider.getInstance(project).documentationTargets(editor, psiFile, target.paramStartOffset)
        }

        for (docTarget in targets) {
            val rawResult = runCatching {
                ProgressManager.getInstance().runProcess(Computable {
                    ReadAction.compute<com.intellij.platform.backend.documentation.DocumentationResult?, RuntimeException> {
                        docTarget.computeDocumentation()
                    }
                }, EmptyProgressIndicator())
            }.getOrNull()
            val resolvedResult = if (rawResult is AsyncDocumentation) {
                runCatching { runBlocking { rawResult.supplier.invoke() } }.getOrNull()
            } else {
                rawResult
            }
            val html = (resolvedResult as? DocumentationData)?.html
            if (DartDocUtil.hasRenderedDocComment(html)) {
                return ParamDocResult(target.paramName, target.paramStartOffset, html!!)
            }
        }

        val fallbackHtml = ReadAction.compute<String?, RuntimeException> {
            if (!psiFile.isValid || project.isDisposed) return@compute null
            val paramRef = DartDocUtil.findEnclosingNamedArgAfterColon(psiFile, caretOffset) ?: return@compute null
            val resolvedParam = DartDocUtil.resolveNamedParameterInCall(paramRef, target.paramName) ?: return@compute null
            DartDocUtil.generateDoc(resolvedParam)
        }
        if (DartDocUtil.hasRenderedDocComment(fallbackHtml)) {
            return ParamDocResult(target.paramName, target.paramStartOffset, fallbackHtml!!)
        }
        return null
    }

    private fun showOrUpdatePopup(lookup: Lookup, editor: Editor, result: ParamDocResult) {
        if (ApplicationManager.getApplication().isHeadlessEnvironment) {
            currentDisplayedParam = result
            return
        }

        val existing = currentPopup
        val existingParam = currentDisplayedParam
        if (existing != null && !existing.isDisposed && existing.isVisible && existingParam == result) {
            existing.setLocation(computePopupLocation(lookup, editor, existing.size).screenPoint)
            return
        }

        hidePopup()

        val htmlPane = JBHtmlPane().apply {
            text = result.html
            caretPosition = 0
            background = UIUtil.getToolTipBackground()
            border = JBUI.Borders.empty(6, 10)
        }
        val scrollPane = ScrollPaneFactory.createScrollPane(htmlPane, true).apply {
            border = JBUI.Borders.empty()
            viewport.background = UIUtil.getToolTipBackground()
        }
        val container = JPanel(BorderLayout()).apply {
            background = UIUtil.getToolTipBackground()
            add(scrollPane, BorderLayout.CENTER)
        }

        val pref = container.preferredSize
        val width = pref.width.coerceIn(JBUI.scale(MIN_POPUP_WIDTH), JBUI.scale(MAX_POPUP_WIDTH))
        val height = pref.height.coerceIn(JBUI.scale(MIN_POPUP_HEIGHT), JBUI.scale(MAX_POPUP_HEIGHT))
        val contentSize = Dimension(width, height)
        container.preferredSize = contentSize

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(container, null)
            .setTitle("Parameter: ${result.paramName}")
            .setRequestFocus(false)
            .setFocusable(false)
            .setMovable(true)
            .setResizable(true)
            .setCancelOnClickOutside(false)
            .setCancelOnOtherWindowOpen(false)
            .setCancelKeyEnabled(false)
            .createPopup()

        val approxTotalHeight = height + JBUI.scale(32)
        val location = computePopupLocation(lookup, editor, Dimension(width, approxTotalHeight))
        currentPopup = popup
        currentDisplayedParam = result
        popup.show(location)
    }

    private fun computePopupLocation(lookup: Lookup, editor: Editor, popupSize: Dimension): RelativePoint {
        val caretPoint = editor.visualPositionToXY(editor.caretModel.visualPosition)
        val screenPt = Point(caretPoint)
        SwingUtilities.convertPointToScreen(screenPt, editor.contentComponent)
        val screenRect = ScreenUtil.getScreenRectangle(screenPt)

        val x = screenPt.x.coerceIn(
            screenRect.x + JBUI.scale(8),
            (screenRect.x + screenRect.width - popupSize.width - JBUI.scale(8)).coerceAtLeast(screenRect.x + JBUI.scale(8)),
        )

        val gap = JBUI.scale(6)
        val aboveY = screenPt.y - popupSize.height - gap
        val belowY = screenPt.y + editor.lineHeight + gap

        val y = if (!lookup.isPositionedAboveCaret && aboveY >= screenRect.y + JBUI.scale(8)) {
            aboveY
        } else if (lookup.isPositionedAboveCaret && belowY + popupSize.height <= screenRect.y + screenRect.height - JBUI.scale(8)) {
            belowY
        } else if (aboveY >= screenRect.y + JBUI.scale(8)) {
            aboveY
        } else {
            belowY
        }

        return RelativePoint.fromScreen(Point(x, y))
    }

    private fun hidePopupOnEdt() {
        if (ApplicationManager.getApplication().isDispatchThread) {
            hidePopup()
        } else {
            ApplicationManager.getApplication().invokeLater({ hidePopup() }, ModalityState.any())
        }
    }

    private fun hidePopup() {
        currentDisplayedParam = null
        val popup = currentPopup
        currentPopup = null
        if (popup != null && !popup.isDisposed) {
            runCatching { popup.cancel() }
            runCatching { Disposer.dispose(popup) }
        }
    }
}
