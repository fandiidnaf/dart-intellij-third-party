// Copyright 2000-2021 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.jetbrains.dart.analysisServer;

import com.intellij.codeInsight.completion.CompletionType;
import com.intellij.codeInsight.lookup.Lookup;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.codeInsight.lookup.LookupEx;
import com.intellij.codeInsight.lookup.LookupManager;
import com.intellij.lang.documentation.ide.IdeDocumentationTargetProvider;
import com.intellij.openapi.application.ReadAction;
import com.intellij.platform.backend.documentation.AsyncDocumentation;
import com.intellij.platform.backend.documentation.DocumentationData;
import com.intellij.platform.backend.documentation.DocumentationResult;
import com.intellij.platform.backend.documentation.DocumentationTarget;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.CodeInsightFixtureTestCase;
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl;
import com.intellij.util.containers.ContainerUtil;
import com.jetbrains.lang.dart.analyzer.DartAnalysisServerService;
import com.jetbrains.lang.dart.ide.documentation.DartNamedArgCompletionDocManager;
import com.jetbrains.lang.dart.lsp.DartBridgeLspServerManager;
import com.jetbrains.lang.dart.sdk.DartConfigurable;
import com.jetbrains.lang.dart.util.DartTestUtils;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public class DartServerCompletionTest extends CodeInsightFixtureTestCase {
  @Override
  public void setUp() throws Exception {
    super.setUp();
    DartTestUtils.configureDartSdk(myModule, myFixture.getTestRootDisposable(), true);
    final DartAnalysisServerService das = DartAnalysisServerService.getInstance(getProject());
    das.serverReadyForRequest();
    // DartServerCompletionContributor picks completion.getSuggestions2 based on the version from server.connected. Without it,
    // completion falls back to a request that current SDKs reject, and the lookup is empty (#857). Fail fast with a clear message.
    PlatformTestUtil.waitWithEventsDispatching("Dart Analysis Server didn't report its version (server.connected)",
                                               () -> !das.getServerVersion().isEmpty(), 30);
    myFixture.setTestDataPath(DartTestUtils.BASE_TEST_DATA_PATH + getBasePath());
    ((CodeInsightTestFixtureImpl)myFixture).canChangeDocumentDuringHighlighting(true);
  }

  @Override
  protected String getBasePath() {
    return "/analysisServer/completion";
  }

  private void doTest() {
    doTest(null, Lookup.NORMAL_SELECT_CHAR);
  }

  private void doTest(@Nullable final String lookupToSelect) {
    doTest(lookupToSelect, Lookup.NORMAL_SELECT_CHAR);
  }

  private void doTest(@Nullable final String lookupToSelect, final char completionChar) {
    myFixture.configureByFile(getTestName(false) + ".dart");
    myFixture.doHighlighting(); // warm up
    myFixture.complete(CompletionType.BASIC);

    if (lookupToSelect != null) {
      selectLookup(lookupToSelect, completionChar);
    }

    myFixture.checkResultByFile(getTestName(false) + ".after.dart");
  }

  private void selectLookup(@NotNull final String lookupToSelect, final char completionChar) {
    final LookupEx activeLookup = LookupManager.getActiveLookup(getEditor());
    assertNotNull(activeLookup);

    final LookupElement lookup = ContainerUtil.find(activeLookup.getItems(), element -> lookupToSelect.equals(element.getLookupString()));

    assertNotNull(lookupToSelect + " is not in the completion list", lookup);

    activeLookup.setCurrentItem(lookup);
    myFixture.finishLookup(completionChar);
  }

  public void testFunctionWithArgsInvocation() {
    doTest("identical");
  }

  public void testKeepOldArgsOnTab() {
    doTest("identical", Lookup.REPLACE_SELECT_CHAR);
  }

  public void testArgsPlaceholderOnTab() {
    doTest("identical", Lookup.REPLACE_SELECT_CHAR);
  }

  public void testEatTailOnTab() {
    doTest("hashCode", Lookup.REPLACE_SELECT_CHAR);
  }

  public void testDoNotEatParenOnTab() {
    doTest("hashCode", Lookup.REPLACE_SELECT_CHAR);
  }

  public void testDoNotEatParenOnTab2() {
    doTest("hashCode", Lookup.REPLACE_SELECT_CHAR);
  }

  public void testDoNotEatTailOnTab() {
    doTest("parse", Lookup.REPLACE_SELECT_CHAR);
  }

  public void testDoNotEatAwaitOnTab() {
    doTest("fooBar", Lookup.REPLACE_SELECT_CHAR);
  }

  // TODO(jwren) revisit to fix or remove
//  public void testDoNotEatListOnTab() {
//    doTest("hashCode", Lookup.REPLACE_SELECT_CHAR);
//  }

  // TODO(jwren) revisit to fix or remove
//  public void testDoNotEatMapOnTab() {
//    doTest("runtimeType", Lookup.REPLACE_SELECT_CHAR);
//  }

  public void testFunctionNoArgsInvocation() {
    doTest();
  }

  // Fails due to https://github.com/dart-lang/sdk/issues/47993
  public void _testFunctionAfterShow() {
    doTest();
  }

  public void testFunctionAsArgument() {
    doTest();
  }

  public void testCaretPlacementInFor() {
    doTest("for");
  }

  public void testWithImportPrefix() {
    doTest();
  }

  public void testInsideIncompleteListLiteral() {
    myFixture.configureByFile(getTestName(false) + ".dart");
    myFixture.doHighlighting();
    myFixture.complete(CompletionType.BASIC);
    assertNotNull(myFixture.getLookup());
  }

  // TODO(jwren) revisit to fix or remove
//  public void testUriCompletionByTab() {
//    final String testName = getTestName(false);
//    myFixture.copyDirectoryToProject(testName, testName);
//
//    final VirtualFile root = ModuleRootManager.getInstance(myModule).getContentRoots()[0];
//    final VirtualFile file = VfsUtilCore.findRelativeFile(testName + "/web/foo.dart", root);
//    assertNotNull(file);
//    myFixture.openFileInEditor(file);
//
//    final EditorTestUtil.CaretAndSelectionState markers = EditorTestUtil.extractCaretAndSelectionMarkers(getEditor().getDocument());
//    getEditor().getCaretModel().moveToOffset(markers.carets().get(0).getCaretOffset(getEditor().getDocument()));
//
//    myFixture.doHighlighting();
//    myFixture.complete(CompletionType.BASIC);
//    selectLookup("package:projectName/libFile.dart", Lookup.REPLACE_SELECT_CHAR);
//    myFixture.checkResultByFile(testName + ".after.dart");
//  }

  public void testIncompleteTernary() {
    doTest("true");
  }

  // TODO(jwren) revisit to fix or remove
//  public void testSorting() {
//    myFixture.configureByText("foo.dart",
//                              """
//                                enum AXX {one, two}
//                                enum AXB {three, four}
//                                void foo({AXX x}) {}
//                                main() {
//                                  foo(x: <caret>);
//                                }""");
//    myFixture.doHighlighting();
//    myFixture.completeBasic();
//    myFixture.assertPreferredCompletionItems(0, "AXX", "AXX.one", "AXX.two", "const", "true", "false",
//                                             "AXB", "AXB.four", "AXB.three", "null", "main",
//                                             "AbstractClassInstantiationError", "ArgumentError",
//                                             "ArgumentError.notNull", "ArgumentError.value",
//                                             "AssertionError", "BidirectionalIterator");
//  }

  public void testNoCompletionAfterDigit() {
    myFixture.configureByText("foo.dart",
                              """
                                main() {
                                  return Foo(bar: 1<caret>, );
                                }
                                class Foo {
                                  final double bar, baz;
                                  const Foo({ this.bar, this.baz, });
                                }
                                """);
    myFixture.doHighlighting();
    myFixture.completeBasic();
    assertNull(myFixture.getLookup());
  }

  public void testLspNamedArgCompletionDoc() throws Exception {
    DartConfigurable.setExperimentalLspFeaturesEnabled(getProject(), true);
    DartAnalysisServerService das = DartAnalysisServerService.getInstance(getProject());
    myFixture.configureByText("main.dart",
                              """
                                /// this is A class
                                class A {
                                  /// this is a doc
                                  final String a;
                                  final String ab;

                                  new({required this.a, this.ab = ''});
                                }

                                void main(List<String> args) {
                                  A(a<caret>)
                                }
                                """);
    DartBridgeLspServerManager bridgeManager = getProject().getService(DartBridgeLspServerManager.class);
    bridgeManager.startBridgeServer();
    try {
      long deadline = System.currentTimeMillis() + 10_000;
      while (!bridgeManager.isClientConnected() && System.currentTimeMillis() < deadline) {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        Thread.sleep(50);
      }
      assertTrue("Bridge LSP server should be connected", bridgeManager.isClientConnected());
      das.updateClientCapabilities(true);
      myFixture.doHighlighting();
      myFixture.complete(CompletionType.BASIC);
      LookupEx activeLookup = LookupManager.getActiveLookup(getEditor());
      assertNotNull("Expected active lookup", activeLookup);
      LookupElement aItem = ContainerUtil.find(activeLookup.getItems(), e -> e.getLookupString().startsWith("a:"));
      assertNotNull("Expected 'a:' in lookup items", aItem);
      Object obj = aItem.getObject();
      assertTrue("Expected DocumentationTarget, got " + obj.getClass(), obj instanceof DocumentationTarget);
      String html = resolveDocumentationHtml((DocumentationTarget)obj);
      assertTrue("Expected field doc in HTML: " + html, html.contains("this is a doc"));
      assertTrue("Expected required String a in HTML: " + html, html.contains("required") && html.contains("String") && html.contains("a"));
    } finally {
      bridgeManager.stopBridgeServer();
      DartConfigurable.setExperimentalLspFeaturesEnabled(getProject(), false);
    }
  }

  public void testLspClassConstructorCompletionDocAndNamedArgHover() throws Exception {
    DartConfigurable.setExperimentalLspFeaturesEnabled(getProject(), true);
    DartAnalysisServerService das = DartAnalysisServerService.getInstance(getProject());
    String code = """
      /// something
      /// ```dart
      /// void main() {
      ///   print("func");
      /// }
      /// ```
      class A {
        /// this is a class field doc
        /// ```dart
        /// void sample() {}
        /// ```
        final String a;

        new({required this.a});
      }

      void main() {
        A
      }
      """;
    PsiFile psiFile = myFixture.configureByText("main.dart", code.replace("  A\n", "  A<caret>\n"));
    DartBridgeLspServerManager bridgeManager = getProject().getService(DartBridgeLspServerManager.class);
    bridgeManager.startBridgeServer();
    try {
      long deadline = System.currentTimeMillis() + 10_000;
      while (!bridgeManager.isClientConnected() && System.currentTimeMillis() < deadline) {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        Thread.sleep(50);
      }
      assertTrue("Bridge LSP server should be connected", bridgeManager.isClientConnected());
      das.updateClientCapabilities(true);
      myFixture.doHighlighting();
      myFixture.complete(CompletionType.BASIC);
      LookupEx activeLookup = LookupManager.getActiveLookup(getEditor());
      assertNotNull("Expected active lookup", activeLookup);

      LookupElement classItem = ContainerUtil.find(activeLookup.getItems(), e ->
        "A".equals(e.getLookupString()) &&
        e.getPsiElement() == null &&
        e.getObject() instanceof DocumentationTarget &&
        hasCompletionKind(e.getObject(), CompletionItemKind.Class));
      assertNotNull("Expected Class 'A' item in lookup", classItem);
      String classHtml = resolveDocumentationHtml((DocumentationTarget)classItem.getObject());
      assertFalse("Raw ```dart fence must be rendered as HTML, got: " + classHtml, classHtml.contains("```dart"));
      assertTrue("Expected class doc text & code in HTML: " + classHtml,
                 classHtml.contains("something") && classHtml.contains("main") && classHtml.contains("func"));

      LookupElement ctorItem = ContainerUtil.find(activeLookup.getItems(), e ->
        e.getLookupString().startsWith("A(") &&
        e.getObject() instanceof DocumentationTarget);
      assertNotNull("Expected Constructor 'A(...)' item in lookup", ctorItem);
      String ctorHtml = resolveDocumentationHtml((DocumentationTarget)ctorItem.getObject());
      assertTrue("Expected constructor fallback class doc in HTML: " + ctorHtml,
                 ctorHtml.contains("something") && ctorHtml.contains("required") && ctorHtml.contains("String"));
      assertFalse("Raw ```dart fence must be rendered as HTML in constructor doc, got: " + ctorHtml, ctorHtml.contains("```dart"));

      LookupManager.getInstance(getProject()).hideActiveLookup();

      // Verify Quick Doc / hover at `A(a:      |)` and `A(a|)`
      String callCode = code.replace("  A\n", "  A(a:      )\n");
      myFixture.configureByText("main.dart", callCode);
      das.updateFilesContent();
      myFixture.doHighlighting();

      int wsOffset = callCode.indexOf("A(a:      )") + "A(a:      ".length();
      List<? extends DocumentationTarget> wsTargets =
        IdeDocumentationTargetProvider.getInstance(getProject()).documentationTargets(getEditor(), getFile(), wsOffset);
      assertFalse("Expected hover target in whitespace after ':'", wsTargets.isEmpty());
      String wsHtml = resolveDocumentationHtml(wsTargets.get(0));
      assertTrue("Expected parameter doc in whitespace after ':', got: " + wsHtml, wsHtml.contains("this is a class field doc"));

      String bareCode = code.replace("  A\n", "  A(a)\n");
      myFixture.configureByText("main.dart", bareCode);
      das.updateFilesContent();
      myFixture.doHighlighting();

      int bareOffset = bareCode.indexOf("A(a)") + "A(a".length();
      List<? extends DocumentationTarget> bareTargets =
        IdeDocumentationTargetProvider.getInstance(getProject()).documentationTargets(getEditor(), getFile(), bareOffset);
      assertFalse("Expected hover target before ':'", bareTargets.isEmpty());
      String bareHtml = resolveDocumentationHtml(bareTargets.get(0));
      assertTrue("Expected parameter doc before ':', got: " + bareHtml, bareHtml.contains("this is a class field doc"));
    } finally {
      bridgeManager.stopBridgeServer();
      DartConfigurable.setExperimentalLspFeaturesEnabled(getProject(), false);
    }
  }

  public void testLspSecondaryNamedArgDocPopupDuringValueCompletion() throws Exception {
    DartConfigurable.setExperimentalLspFeaturesEnabled(getProject(), true);
    DartAnalysisServerService das = DartAnalysisServerService.getInstance(getProject());
    String code = """
      class A {
        /// this is a class field doc
        /// ```dart
        /// void sample() {}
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
      """;
    myFixture.configureByText("main.dart", code);
    DartBridgeLspServerManager bridgeManager = getProject().getService(DartBridgeLspServerManager.class);
    bridgeManager.startBridgeServer();
    try {
      long deadline = System.currentTimeMillis() + 10_000;
      while (!bridgeManager.isClientConnected() && System.currentTimeMillis() < deadline) {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        Thread.sleep(50);
      }
      assertTrue("Bridge LSP server should be connected", bridgeManager.isClientConnected());
      das.updateClientCapabilities(true);
      myFixture.doHighlighting();

      DartNamedArgCompletionDocManager manager = new DartNamedArgCompletionDocManager(getProject());

      // 1. Completion active at `A(a:      |)` -> resolves parameter `a` doc HTML
      int wsOffset = code.indexOf("A(a:      );") + "A(a:      ".length();
      getEditor().getCaretModel().moveToOffset(wsOffset);
      myFixture.complete(CompletionType.BASIC);
      assertNotNull("Expected value completion lookup after ':'", LookupManager.getActiveLookup(getEditor()));
      var wsDoc = manager.resolveNamedArgDocHtml(getEditor(), getFile(), wsOffset);
      assertNotNull("Expected secondary parameter doc in whitespace after ':'", wsDoc);
      assertEquals("a", wsDoc.getParamName());
      assertTrue("Expected rendered field doc: " + wsDoc.getHtml(), wsDoc.getHtml().contains("this is a class field doc"));
      assertFalse(wsDoc.getHtml().contains("```dart"));
      LookupManager.getInstance(getProject()).hideActiveLookup();

      // 2. Completion active at `A(a: my|)` -> still resolves parameter `a` doc HTML
      int typingOffset = code.indexOf("A(a: my);") + "A(a: my".length();
      getEditor().getCaretModel().moveToOffset(typingOffset);
      myFixture.complete(CompletionType.BASIC);
      var typingDoc = manager.resolveNamedArgDocHtml(getEditor(), getFile(), typingOffset);
      assertNotNull("Expected secondary parameter doc while typing value", typingDoc);
      assertEquals("a", typingDoc.getParamName());
      assertTrue(typingDoc.getHtml().contains("this is a class field doc"));
      LookupManager.getInstance(getProject()).hideActiveLookup();

      // 3. Parameter `b` without `///` doc -> suppressed
      int noDocOffset = code.indexOf("A(b:   );") + "A(b:   ".length();
      var noDoc = manager.resolveNamedArgDocHtml(getEditor(), getFile(), noDocOffset);
      assertNull("Expected no secondary doc for parameter without /// comment", noDoc);
    } finally {
      bridgeManager.stopBridgeServer();
      DartConfigurable.setExperimentalLspFeaturesEnabled(getProject(), false);
    }
  }

  private static boolean hasCompletionKind(@NotNull Object obj, @NotNull CompletionItemKind expectedKind) {
    try {
      var method = obj.getClass().getMethod("getCompletionItem");
      Object item = method.invoke(obj);
      return item instanceof CompletionItem ci && ci.getKind() == expectedKind;
    } catch (Exception ignored) {
      return false;
    }
  }

  private static @NotNull String resolveDocumentationHtml(@NotNull DocumentationTarget target) throws Exception {
    DocumentationResult docResult = ReadAction.compute(() -> target.computeDocumentation());
    if (docResult instanceof AsyncDocumentation asyncDoc) {
      docResult = BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, cont) -> asyncDoc.getSupplier().invoke(cont));
    }
    assertTrue("Expected DocumentationData, got " + docResult, docResult instanceof DocumentationData);
    return ((DocumentationData)docResult).getHtml();
  }

  // TODO(jwren) revisit to fix or remove
//  public void testNotYetImportedClass() {
//    doTest();
//  }

  // TODO(jwren) revisit to fix or remove
//  public void testExistingImports() {
//    myFixture.configureByFiles(getTestName(false) + ".dart", "ExistingImportLibrary.dart");
//    myFixture.doHighlighting();
//    myFixture.complete(CompletionType.BASIC);
//    final LookupEx activeLookup = LookupManager.getActiveLookup(getEditor());
//    assertNotNull(activeLookup);
//    final List<LookupElement> matches = ContainerUtil.findAll(
//      activeLookup.getItems(), element -> element.getLookupString().equals("Process"));
//    // Since we've already imported ExistingImportLibrary.dart which re-exports Process, we should only have one suggestion for it.
//    assertEquals(1, matches.size());
//    activeLookup.setCurrentItem(matches.get(0));
//    myFixture.finishLookup(Lookup.NORMAL_SELECT_CHAR);
//    myFixture.checkResultByFile(getTestName(false) + ".after.dart");
//  }

  // TODO(jwren) revisit to fix or remove
//  public void testConstructorParens() { doTest(); }
}
