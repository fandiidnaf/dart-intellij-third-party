// Copyright 2000-2021 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package com.jetbrains.lang.dart.documentation;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.codeInsight.lookup.LookupManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.util.PsiTreeUtil;
import com.jetbrains.lang.dart.DartCodeInsightFixtureTestCase;
import com.jetbrains.lang.dart.ide.completion.DartLookupObject;
import com.jetbrains.lang.dart.ide.documentation.DartDocumentationProvider;
import com.jetbrains.lang.dart.psi.DartComponent;
import com.jetbrains.lang.dart.sdk.DartConfigurable;
import com.jetbrains.lang.dart.sdk.DartSdk;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;

/**
 * Test the {@link com.jetbrains.lang.dart.ide.documentation.DartDocumentationProvider} class.
 * <p>
 * This class is responsible for providing documentation to the IDE, such as the quick navigation info and the documentation URLs.
 */
public class DartDocumentationProviderTest extends DartCodeInsightFixtureTestCase {

  private final DartDocumentationProvider myProvider = new DartDocumentationProvider();

  private void doTestQuickNavigateInfo(String fileContents) {
    final int caretOffset = fileContents.indexOf("<caret>");
    assertTrue(caretOffset != -1);
    final String realContents = fileContents.substring(0, caretOffset) + fileContents.substring(caretOffset + "<caret>".length());
    final PsiFile psiFile = myFixture.addFileToProject("test.dart", realContents);
    final PsiElement element = PsiTreeUtil.getParentOfType(psiFile.findElementAt(caretOffset), DartComponent.class);
    assertNotNull("target element not found at offset " + caretOffset, element);
    assertNull(myProvider.getQuickNavigateInfo(element, element));
  }

  private void doTestDocUrl(@NotNull final String expectedUrl, @NotNull final String fileRelPath, @NotNull final String declText) {
    final String filePath = DartSdk.getDartSdk(getProject()).getHomePath() + "/lib/" + fileRelPath;
    final VirtualFile file = LocalFileSystem.getInstance().findFileByPath(filePath);
    final PsiFile psiFile = PsiManager.getInstance(getProject()).findFile(file);
    final int caretOffset = psiFile.getText().indexOf(declText);
    assertTrue(caretOffset != -1);
    final PsiElement element = PsiTreeUtil.getParentOfType(psiFile.findElementAt(caretOffset), DartComponent.class);
    assertNotNull("target element not found at offset " + caretOffset, element);
    assertSameElements(myProvider.getUrlFor(element, element), Collections.singletonList(expectedUrl));
  }

  public void testFieldRef() {
    doTestQuickNavigateInfo("class A { int <caret>x; foo() => x; }");
  }

  public void testFunctionRef() {
    doTestQuickNavigateInfo("<caret>f(); g() => f();");
  }

  public void testEnumRef() {
    doTestQuickNavigateInfo("enum E { <caret>E1 } var e = E.E1;");
  }

  public void testPsiDirectoryRef() {
    final PsiFile psiFile = myFixture.addFileToProject("test.dart", "/// test docs\nvoid() main() {}");
    final PsiDirectory psiDirectory = psiFile.getContainingDirectory();

    String generatedDocs = myProvider.generateDoc(psiDirectory, null);
    assertNull("expected no docs for directory", generatedDocs);
  }

  public void testDocUrls() {
    doTestDocUrl("https://api.dart.dev/stable/dart-core/int-class.html",
                 "core/int.dart",
                 "abstract class int extends num {");
    doTestDocUrl("https://api.dart.dev/stable/dart-core/String/String.fromCharCodes.html",
                 "core/string.dart",
                 "external factory String.fromCharCodes(Iterable<int> charCodes,");
    doTestDocUrl("https://api.dart.dev/stable/dart-core/List/List.html",
                 "core/list.dart",
                 "external factory List([int length]);");
    doTestDocUrl("https://api.dart.dev/stable/dart-core/int/int.fromEnvironment.html",
                 "core/int.dart",
                 "external const factory int.fromEnvironment(String name, {int defaultValue});");
    doTestDocUrl("https://api.dart.dev/stable/dart-math/cos.html",
                 "math/math.dart",
                 "external double cos(num radians);");
    doTestDocUrl("https://api.dart.dev/stable/dart-core/List/length.html",
                 "core/list.dart",
                 "set length(int newLength);");
  }

  public void testGenerateDocWithAndWithoutActiveLookup() {
    DartConfigurable.setExperimentalLspFeaturesEnabled(getProject(), true);

    final PsiFile psiFile = myFixture.addFileToProject("test.dart",
      "/// Documentation for class A\n" +
      "class A {\n" +
      "  /// Documentation for property prop\n" +
      "  int prop;\n" +
      "}");
    myFixture.configureFromExistingVirtualFile(psiFile.getVirtualFile());

    // 1. Without an active lookup, generateDoc generates doc for class directly
    final PsiElement classElement = PsiTreeUtil.getParentOfType(psiFile.findElementAt(psiFile.getText().indexOf("A {")), DartComponent.class);
    assertNotNull(classElement);
    final String classDoc = myProvider.generateDoc(classElement, null);
    assertNotNull("Expected non-null doc without active lookup for class", classDoc);
    assertTrue("Expected doc to contain class documentation", classDoc.contains("Documentation for class A"));

    // 2. Without an active lookup, generateDoc generates doc for class property directly
    final PsiElement propertyElement = PsiTreeUtil.getParentOfType(psiFile.findElementAt(psiFile.getText().indexOf("prop;")), DartComponent.class);
    assertNotNull(propertyElement);
    final String propDoc = myProvider.generateDoc(propertyElement, null);
    assertNotNull("Expected non-null doc without active lookup for property", propDoc);
    assertTrue("Expected doc to contain property documentation", propDoc.contains("Documentation for property prop"));
    assertTrue("Expected doc to contain containing class info", propDoc.contains("Containing class:</b> A"));

    // 3. With an active lookup containing DartLookupObject, generateDoc generates doc
    LookupElement lookupElement =
      LookupElementBuilder.create(new DartLookupObject(getProject(), null, 0), "A");
    LookupManager.getInstance(getProject()).showLookup(myFixture.getEditor(), lookupElement);
    try {
      final String doc = myProvider.generateDoc(classElement, null);
      assertNotNull("Expected non-null doc with active DartLookupObject", doc);
      assertTrue("Expected doc to contain class documentation", doc.contains("Documentation for class A"));
    }
    finally {
      LookupManager.getInstance(getProject()).hideActiveLookup();
    }
  }

  public void testConstructorFieldFormalParameterLookupDoc() {
    final PsiFile psiFile = myFixture.addFileToProject("main.dart",
      "/// this is main bab\n" +
      "class Main {\n" +
      "  /// name bro\n" +
      "  final String name;\n" +
      "  /// hello bro\n" +
      "  final String hello;\n" +
      "  Main({required this.name, required this.hello});\n" +
      "}");
    myFixture.configureFromExistingVirtualFile(psiFile.getVirtualFile());

    final int nameParamOffset = psiFile.getText().indexOf("this.name") + "this.".length();
    final org.dartlang.analysis.server.protocol.Location location =
      new org.dartlang.analysis.server.protocol.Location(psiFile.getVirtualFile().getPath(), nameParamOffset, 4, 1, 1, 1, 5);
    final DartLookupObject lookupObject = new DartLookupObject(getProject(), location, 0);

    final PsiElement resolvedElement = myProvider.getDocumentationElementForLookupItem(getPsiManager(), lookupObject, null);
    assertNotNull("Expected resolved element for constructor field parameter lookup", resolvedElement);

    final String doc = myProvider.generateDoc(resolvedElement, null);
    assertNotNull("Expected generated doc for constructor field parameter lookup", doc);
    assertTrue("Expected doc to contain field documentation", doc.contains("name bro"));
    assertTrue("Expected doc to contain containing class info", doc.contains("Containing class:</b> Main"));
  }

  public void testNewConstructorFieldFormalParameterLookupDoc() {
    final PsiFile psiFile = myFixture.addFileToProject("main.dart",
      "class A {\n" +
      "  /// this is a doc\n" +
      "  final String a;\n" +
      "  new({required this.a});\n" +
      "}");
    myFixture.configureFromExistingVirtualFile(psiFile.getVirtualFile());

    final int paramOffset = psiFile.getText().indexOf("this.a") + "this.".length();
    final org.dartlang.analysis.server.protocol.Location location =
      new org.dartlang.analysis.server.protocol.Location(psiFile.getVirtualFile().getPath(), paramOffset, 1, 4, 21, 4, 22);
    final DartLookupObject lookupObject = new DartLookupObject(getProject(), location, 0);

    final PsiElement resolvedElement = myProvider.getDocumentationElementForLookupItem(getPsiManager(), lookupObject, null);
    assertNotNull("Expected resolved element for new(...) constructor field parameter lookup", resolvedElement);

    final String doc = myProvider.generateDoc(resolvedElement, null);
    assertNotNull("Expected generated doc for new(...) constructor field parameter lookup", doc);
    assertTrue("Expected doc to contain field documentation", doc.contains("this is a doc"));
    assertTrue("Expected doc to contain containing class info", doc.contains("Containing class:</b> A"));
  }

  public void testCustomDocumentationElementNamedArgColonWhitespaceAndBareArg() {
    final String code = """
      class A {
        /// this is a doc
        final String a;
        new({required this.a});
      }

      void main() {
        final myVar = 'x';
        A(a:      );
        A(a:);
        A(a);
        A(a: myVar);
      }""";
    final PsiFile psiFile = myFixture.addFileToProject("main.dart", code);
    myFixture.configureFromExistingVirtualFile(psiFile.getVirtualFile());

    // 1. Whitespace after ':' (`A(a:      |)`)
    final int wsOffset = code.indexOf("A(a:      );") + "A(a:      ".length();
    final PsiElement wsTarget = myProvider.getCustomDocumentationElement(myFixture.getEditor(), psiFile, psiFile.findElementAt(wsOffset), wsOffset);
    assertNotNull("Expected resolved parameter element in whitespace after ':'", wsTarget);
    final String wsDoc = myProvider.generateDoc(wsTarget, null);
    assertNotNull(wsDoc);
    assertTrue("Expected doc in whitespace after ':', got: " + wsDoc, wsDoc.contains("this is a doc"));

    // 2. Right after ':' (`A(a:|)`)
    final int colonOffset = code.indexOf("A(a:);") + "A(a:".length();
    final PsiElement colonTarget = myProvider.getCustomDocumentationElement(myFixture.getEditor(), psiFile, psiFile.findElementAt(colonOffset), colonOffset);
    assertNotNull("Expected resolved parameter element right after ':'", colonTarget);
    assertTrue(myProvider.generateDoc(colonTarget, null).contains("this is a doc"));

    // 3. Before ':' (`A(a|)`)
    final int bareOffset = code.indexOf("A(a);") + "A(a".length();
    final PsiElement bareTarget = myProvider.getCustomDocumentationElement(myFixture.getEditor(), psiFile, psiFile.findElementAt(bareOffset), bareOffset);
    assertNotNull("Expected resolved parameter element before ':'", bareTarget);
    assertTrue(myProvider.generateDoc(bareTarget, null).contains("this is a doc"));

    // 4. Inside value expression (`A(a: myVar)`): must NOT override myVar.
    final int valueOffset = code.indexOf("A(a: myVar);") + "A(a: my".length();
    assertNull(myProvider.getCustomDocumentationElement(myFixture.getEditor(), psiFile, psiFile.findElementAt(valueOffset), valueOffset));
  }
}
