// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.jetbrains.lang.dart.ide.documentation;

import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.NlsSafe;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.psi.PsiComment;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiErrorElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiWhiteSpace;
import com.intellij.psi.tree.IElementType;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.util.ArrayUtil;
import com.intellij.util.SmartList;
import com.jetbrains.lang.dart.DartBundle;
import com.jetbrains.lang.dart.DartLanguage;
import com.jetbrains.lang.dart.DartTokenTypes;
import com.jetbrains.lang.dart.DartTokenTypesSets;
import com.jetbrains.lang.dart.psi.*;
import com.jetbrains.lang.dart.sdk.DartSdk;
import com.jetbrains.lang.dart.util.DartClassResolveResult;
import com.jetbrains.lang.dart.util.DartGenericSpecialization;
import com.jetbrains.lang.dart.util.DartPresentableUtil;
import com.jetbrains.lang.dart.util.DartResolveUtil;
import com.jetbrains.lang.dart.util.UsefulPsiTreeUtil;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;

import static com.intellij.markdown.utils.MarkdownToHtmlConverterKt.convertMarkdownToHtml;

public final class DartDocUtil {
  private static final String FORMATTED_HOVER_SDK_VERSION = "2.14";

  public static final String SINGLE_LINE_DOC_COMMENT = "///";
  private static final String NBSP = "&nbsp;";
  private static final String GT = "&gt;";
  private static final String LT = "&lt;";

  private static final Pattern FENCED_LANGUAGE_BLOCK_PATTERN = Pattern.compile("(?m)^\\s*```[a-zA-Z0-9_+-]+\\s*$");

  public static @Nullable @Nls String generateDoc(PsiElement element) {
    if (element == null) return null;

    final DartFieldFormalParameter fieldFormalParameter = PsiTreeUtil.getParentOfType(element, DartFieldFormalParameter.class, false);
    if (fieldFormalParameter != null) {
      PsiElement target = fieldFormalParameter.getReferenceExpression().resolve();
      if (target == null) {
        final DartClass dartClass = PsiTreeUtil.getParentOfType(fieldFormalParameter, DartClass.class);
        if (dartClass != null) {
          final List<DartComponent> members = dartClass.findMembersByName(fieldFormalParameter.getReferenceExpression().getText());
          if (!members.isEmpty()) {
            target = members.get(0);
          }
        }
      }
      if (target != null) {
        element = target;
      }
    }
    else if (element instanceof DartReferenceExpression || element.getParent() instanceof DartReferenceExpression) {
      final DartReferenceExpression ref = (DartReferenceExpression)(element instanceof DartReferenceExpression ? element : element.getParent());
      if (!(element instanceof DartComponent)) {
        final PsiElement target = ref.resolve();
        if (target != null) {
          element = target;
        }
      }
    }

    DartComponent namedComponent = findDartComponent(element);
    if (namedComponent == null) {
      return null;
    }

    final String signatureHtml;
    {
      final StringBuilder builder = new StringBuilder();
      appendSignature(namedComponent, builder);
      signatureHtml = builder.toString();
    }

    final String containingLibraryName;
    final PsiFile file = element.getContainingFile();
    if (file != null) {
      containingLibraryName = DartResolveUtil.getLibraryName(file);
    }
    else {
      containingLibraryName = null;
    }

    final String containingClassDescription;
    final DartClass dartClass = PsiTreeUtil.getParentOfType(namedComponent, DartClass.class);
    if (dartClass != null) {
      final StringBuilder builder = new StringBuilder();
      builder.append(dartClass.getName());
      appendTypeParams(builder, dartClass.getTypeParameters());
      containingClassDescription = builder.toString();
    }
    else {
      containingClassDescription = null;
    }

    String docText = getDocumentationText(namedComponent);
    if (docText == null && namedComponent.isConstructor() && dartClass != null) {
      docText = getDocumentationText(dartClass);
    }
    return generateDoc(element.getProject(), signatureHtml, true, docText, containingLibraryName, containingClassDescription, null, false);
  }

  private static @NotNull String formatSignature(@NotNull @NlsSafe String signature) {
    // Match the first open paren, "(", but ignore a starting "(new)" or "(const)" patterns.
    final int offsetToOpenParen = signature.indexOf('(', 1);

    // If this signature doesn't have a '(', return
    if (offsetToOpenParen < 0) {
      return StringUtil.escapeXmlEntities(signature);
    }

    String[] strings = signatureSplit(signature);
    if (strings.length == 1) {
      return StringUtil.escapeXmlEntities(signature);
    }

    StringBuilder stringBuilder = new StringBuilder();
    for (int i = 0; i < strings.length; i++) {
      stringBuilder.append(StringUtil.escapeXmlEntities(strings[i]));
      if (i + 1 != strings.length) {
        stringBuilder.append(",<br>");
        stringBuilder.append(StringUtil.repeat(NBSP, offsetToOpenParen + 1));
      }
    }
    return stringBuilder.toString();
  }

  /**
   * Split around the ", " pattern, when not in a generic or function parameter (inside a nested parenthesize.)
   */
  private static String @NotNull [] signatureSplit(final @NotNull String str) {
    List<String> result = new SmartList<>();

    int beginningOffset = 0;
    int genericDepth = 0;
    int parenDepth = 0;
    for (int i = 0; i < str.length(); i++) {
      final char c = str.charAt(i);
      if (c == '<') {
        genericDepth++;
      }
      else if (c == '>') {
        genericDepth = Math.max(genericDepth - 1, 0);
      }
      else if (c == '(') {
        parenDepth++;
      }
      else if (c == ')') {
        parenDepth = Math.max(parenDepth - 1, 0);
      }
      else if (c == ',' && genericDepth == 0 && parenDepth == 1) {
        result.add(str.substring(beginningOffset, i));
        beginningOffset = i + 1;
        while (beginningOffset + 1 < str.length() && str.charAt(beginningOffset) == ' ') {
          beginningOffset++;
        }
      }
    }
    result.add(str.substring(beginningOffset));
    return ArrayUtil.toStringArray(result);
  }

  public static @NotNull @NlsSafe String generateDoc(@NotNull Project project,
                                                     @Nullable @NlsSafe String signature,
                                                     boolean signatureIsHtml,
                                                     @Nullable @NlsSafe String docText,
                                                     @Nullable @NlsSafe String containingLibraryName,
                                                     @Nullable @NlsSafe String containingClassDescription,
                                                     @Nullable @NlsSafe String staticType,
                                                     boolean compactPresentation) {
    final boolean hasContainingLibraryName = StringUtil.isNotEmpty(containingLibraryName);
    final boolean hasContainingClassDescription = StringUtil.isNotEmpty(containingClassDescription);
    final boolean hasStaticType = StringUtil.isNotEmpty(staticType);
    // generate
    final StringBuilder builder = new StringBuilder();
    builder.append("<code>");
    if (hasContainingLibraryName) {
      builder.append("<b>");
      builder.append(StringUtil.escapeXmlEntities(containingLibraryName));
      builder.append("</b>");
      builder.append("<br>");
    }
    if (signature != null) {
      if (signatureIsHtml) {
        builder.append(signature);
      }
      else {
        DartSdk sdk = DartSdk.getDartSdk(project);
        if (sdk != null && StringUtil.compareVersionNumbers(sdk.getVersion(), FORMATTED_HOVER_SDK_VERSION) >= 0) {
          builder.append(StringUtil.replace(StringUtil.replace(StringUtil.escapeXmlEntities(signature), "\n", "<br/>"), " ", NBSP));
        }
        else {
          builder.append(formatSignature(signature));
        }
      }
      builder.append("<br>");
    }
    if (hasContainingClassDescription) {
      builder.append("<br>");
      builder.append("<b>").append(DartBundle.message("doc.popup.containing.class")).append("</b> ");
      builder.append(StringUtil.escapeXmlEntities(containingClassDescription));
      builder.append("<br>");
    }
    if (hasStaticType) {
      if (!compactPresentation) {
        builder.append("<br>");
      }
      builder.append("<b>").append(DartBundle.message("doc.popup.type")).append("</b> ");
      builder.append(StringUtil.escapeXmlEntities(staticType));
      builder.append("<br>");
    }
    builder.append("<br>");
    builder.append("</code>\n");
    if (docText != null) {
      List<String> lines = StringUtil.split(docText, "\n", true, false);
      String normalizedDoc = String.join("\n", lines);
      if (FENCED_LANGUAGE_BLOCK_PATTERN.matcher(normalizedDoc).find()) {
        String rendered = DocMarkdownToHtmlConverter.convert(project, normalizedDoc, DartLanguage.INSTANCE).trim();
        builder.append(StringUtil.trimStart(rendered, "<hr />"));
      }
      else {
        builder.append(convertMarkdownToHtml(handleInlineCodeBlocks(normalizedDoc)));
      }
    }
    // done
    return builder.toString().trim();
  }

  /**
   * This method converts all in-line code blocks such as "[text]" and "[:text:]", that are not followed by "()" to "<code>text</code>".
   */
  private static @NotNull String handleInlineCodeBlocks(final @NotNull String text) {
    // This method does the following:
    // - Create a new StringBuilder
    // - Loops through the passed markdown text one character at a time, writing the char to the StringBuilder in most cases
    // - In cases where some <pre><code> or </pre></code>, inSourceCodeBlock is set appropriately
    // - When some "[*]" is encountered that is not followed by "()", the contents are replaced with "<code>*</code>"
    // - Return the result of the StringBuilder

    // The following start and end tags are inserted by MarkdownUtil.replaceCodeBlock().
    final String START_TAGS = "<pre><code>";
    final String END_TAGS = "</code></pre>";

    boolean inSourceCodeBlock = false;
    StringBuilder builder = new StringBuilder();
    for (int i = 0; i < text.length(); ) {
      char c = text.charAt(i);
      if (c == '<') {
        if (text.regionMatches(i, START_TAGS, 0, START_TAGS.length())) {
          inSourceCodeBlock = true;
        }
        else if (text.regionMatches(i, END_TAGS, 0, END_TAGS.length())) {
          inSourceCodeBlock = false;
        }
      }
      else if (c == '[' && !inSourceCodeBlock) {
        int indexOfClose = text.indexOf(']', i + 1);
        if (indexOfClose != -1 && (indexOfClose == text.length() - 1 || text.charAt(indexOfClose + 1) != '(')) {
          builder.append("<code>");
          String codeSnippet = text.substring(i + 1, indexOfClose);
          if (codeSnippet.startsWith(":") && codeSnippet.endsWith(":")) {
            codeSnippet = codeSnippet.substring(1, codeSnippet.length() - 2);
          }
          builder.append(codeSnippet);
          builder.append("</code>");
          i = indexOfClose + 1;
          continue;
        }
      }
      builder.append(c);
      i++;
    }
    return builder.toString();
  }

  public static @Nullable @NlsSafe String getSignature(@NotNull PsiElement element) {
    if (!(element instanceof DartComponent)) {
      element = element.getParent();
    }
    if (element instanceof DartComponentName && element.getParent() instanceof DartComponent) {
      element = element.getParent();
    }
    if (element instanceof DartComponent) {
      final StringBuilder sb = new StringBuilder();
      appendSignature((DartComponent)element, sb);
      if (!sb.isEmpty()) return sb.toString();
    }
    return null;
  }

  private static void appendSignature(final DartComponent namedComponent, final StringBuilder builder) {
    if (namedComponent instanceof DartClass) {
      appendClassSignature(builder, (DartClass)namedComponent);
    }
    else if (namedComponent instanceof DartFunctionDeclarationWithBodyOrNative) {
      appendFunctionSignature(builder, namedComponent, ((DartFunctionDeclarationWithBodyOrNative)namedComponent).getReturnType());
    }
    else if (namedComponent instanceof DartFunctionTypeAlias) {
      builder.append("typedef ");
      appendFunctionSignature(builder, namedComponent, ((DartFunctionTypeAlias)namedComponent).getReturnType());
    }
    else if (namedComponent.isConstructor()) {
      DartClass dartClass = PsiTreeUtil.getParentOfType(namedComponent, DartClass.class);
      if (dartClass != null) {
        appendConstructorSignature(builder, namedComponent, dartClass);
      }
    }
    else if (namedComponent instanceof DartMethodDeclaration) {
      appendFunctionSignature(builder, namedComponent, ((DartMethodDeclaration)namedComponent).getReturnType());
    }
    else if (namedComponent instanceof DartVarAccessDeclaration) {
      appendVariableSignature(builder, namedComponent, ((DartVarAccessDeclaration)namedComponent).getType());
    }
    else if (namedComponent instanceof DartGetterDeclaration) {
      builder.append("get ");
      appendFunctionSignature(builder, namedComponent, ((DartGetterDeclaration)namedComponent).getReturnType());
    }
    else if (namedComponent instanceof DartSetterDeclaration) {
      builder.append("set ");
      appendFunctionSignature(builder, namedComponent, ((DartSetterDeclaration)namedComponent).getReturnType());
    }
    else if (namedComponent instanceof DartEnumConstantDeclaration) {
      builder.append(((DartEnumDefinition)namedComponent.getParent()).getName()).append(" ");
      builder.append("<b>").append(namedComponent.getName()).append("</b>");
    }
    else if (namedComponent instanceof DartNormalFormalParameter) {
      final DartType type = DartResolveUtil.findType(namedComponent);
      appendVariableSignature(builder, namedComponent, type);
    }
    else if (namedComponent instanceof DartSimpleFormalParameter) {
      appendVariableSignature(builder, namedComponent, ((DartSimpleFormalParameter)namedComponent).getType());
    }
  }


  public static @Nullable DartComponent findDartComponent(final @Nullable PsiElement element) {
    if (element == null) return null;
    if (!(element instanceof DartComponent) && !(element.getParent() instanceof DartComponent)) {
      return null;
    }
    DartComponent namedComponent = (DartComponent)(element instanceof DartComponent ? element : element.getParent());
    if (namedComponent instanceof DartComponentName && namedComponent.getParent() instanceof DartComponent) {
      namedComponent = (DartComponent)namedComponent.getParent();
    }
    return namedComponent;
  }

  public static @Nullable String getDocumentationText(final @NotNull DartComponent dartComponent) {
    // PSI is not perfect currently, doc comment may be not part of the corresponding DartComponent element, so docs are searched for in several places:
    // - direct child of this DartComponent
    // - previous sibling (or previous sibling of parent element if this element is first child of its parent DartClassMembers)
    // Consequent line doc comments (///) are joined

    // 1. Look for multiline doc comment as direct child
    final DartDocComment multilineComment = PsiTreeUtil.getChildOfType(dartComponent, DartDocComment.class);
    if (multilineComment != null) return getMultilineDocCommentText(multilineComment);

    // 2. Look for single line doc comments as direct children
    final PsiComment[] childComments = PsiTreeUtil.getChildrenOfType(dartComponent, PsiComment.class);
    if (childComments != null) {
      //
      final String docText = getSingleLineDocCommentsText(childComments);
      if (docText != null) return docText;
    }

    PsiElement anchorElement = dartComponent;

    final PsiElement parent = dartComponent.getParent();
    if (parent instanceof DartClassMembers && parent.getFirstChild() == dartComponent) {
      anchorElement = parent;
    }
    else if (dartComponent instanceof DartVarAccessDeclaration) {
      anchorElement = parent;
      if (parent != null && parent.getParent() instanceof DartClassMembers && parent.getParent().getFirstChild() == parent) {
        anchorElement = parent.getParent();
      }
    }

    // 3. Look for multiline doc comment or line doc comments as previous siblings
    final List<PsiComment> siblingComments = new ArrayList<>();
    PsiElement previous = anchorElement;
    while ((previous = UsefulPsiTreeUtil.getPrevSiblingSkipWhiteSpaces(previous, true)) instanceof PsiComment) {
      if (previous instanceof DartDocComment) {
        return getMultilineDocCommentText((DartDocComment)previous);
      }
      siblingComments.addFirst((PsiComment)previous);
    }

    if (!siblingComments.isEmpty()) {
      return getSingleLineDocCommentsText(siblingComments.toArray(new PsiComment[0]));
    }

    return null;
  }

  private static @NotNull String getMultilineDocCommentText(final @NotNull DartDocComment docComment) {
    final StringBuilder buf = new StringBuilder();
    boolean afterAsterisk = false;

    for (PsiElement child = docComment.getFirstChild(); child != null; child = child.getNextSibling()) {
      final IElementType elementType = child.getNode().getElementType();
      final String text = child.getText();

      if (elementType != DartTokenTypesSets.MULTI_LINE_DOC_COMMENT_START &&
          elementType != DartTokenTypesSets.DOC_COMMENT_LEADING_ASTERISK &&
          elementType != DartTokenTypesSets.MULTI_LINE_COMMENT_END) {
        int newLinesCount;
        if (child instanceof PsiWhiteSpace && (newLinesCount = StringUtil.countNewLines(text)) > 0) {
          buf.append(StringUtil.repeatSymbol('\n', newLinesCount));
        }
        else {
          if (afterAsterisk && text.startsWith(" ")) {
            buf.append(text.substring(1));
          }
          else {
            buf.append(text);
          }
        }
      }

      afterAsterisk = elementType == DartTokenTypesSets.DOC_COMMENT_LEADING_ASTERISK;
    }

    return buf.toString();
  }

  private static @Nullable String getSingleLineDocCommentsText(final PsiComment @NotNull [] comments) {
    StringBuilder buf = null;

    for (PsiComment comment : comments) {
      if (comment.getNode().getElementType() == DartTokenTypesSets.SINGLE_LINE_DOC_COMMENT) {
        if (buf == null) {
          buf = new StringBuilder();
        }
        else {
          buf.append('\n');
        }

        final String text = comment.getText();
        if (text.startsWith(SINGLE_LINE_DOC_COMMENT + " ")) {
          buf.append(StringUtil.trimStart(text, SINGLE_LINE_DOC_COMMENT + " "));
        }
        else {
          buf.append(StringUtil.trimStart(text, SINGLE_LINE_DOC_COMMENT));
        }
      }
    }

    return buf == null ? null : buf.toString();
  }

  private static void appendConstructorSignature(final StringBuilder builder, final DartComponent component, final DartClass dartClass) {
    if (component instanceof DartNamedConstructorDeclaration || component instanceof DartFactoryConstructorDeclaration) {
      builder.append("<b>").append(dartClass.getName()).append(".</b>");
    }
    appendFunctionSignature(builder, component, dartClass.getName());
  }

  private static void appendVariableSignature(final @NotNull StringBuilder builder,
                                              final @NotNull DartComponent component,
                                              final @Nullable DartType type) {
    if (type == null) {
      builder.append("var ");
    }
    else {
      appendDartType(builder, type);
      builder.append(" ");
    }
    builder.append("<b>").append(component.getName()).append("</b>");
  }

  private static void appendDartType(final @NotNull StringBuilder builder, final @NotNull DartType type) {
    final DartReferenceExpression expression = type.getReferenceExpression();
    if (expression != null) {
      builder.append(StringUtil.escapeXmlEntities(expression.getText()));
      appendTypeArguments(builder, type);
    }
    else {
      builder.append("Function"); // functionType
    }
  }

  private static void appendTypeArguments(final @NotNull StringBuilder builder, final @NotNull DartType type) {
    final DartTypeArguments typeArguments = type.getTypeArguments();
    if (typeArguments != null) {
      final DartTypeList typeList = typeArguments.getTypeList();
      final List<DartType> children = typeList.getTypeList();
      if (!children.isEmpty()) {
        builder.append(LT);
        appendDartTypeList(builder, children);
        builder.append(GT);
      }
    }
  }

  private static void appendClassSignature(final StringBuilder builder, final @NotNull DartClass dartClass) {
    if (dartClass.isEnum()) {
      builder.append("enum <b>").append(dartClass.getName()).append("</b>");
      return;
    }

    if (dartClass.isAbstract()) {
      builder.append("abstract ");
    }

    builder.append("class <b>").append(dartClass.getName()).append("</b>");
    appendTypeParams(builder, dartClass.getTypeParameters());

    final List<DartType> mixins = dartClass.getMixinsList();
    final DartType superClass = dartClass.getSuperClass();
    if (superClass != null) {
      builder.append(" extends ").append(StringUtil.escapeXmlEntities(superClass.getText()));
    }

    if (!mixins.isEmpty()) {
      builder.append(" with ");
      appendDartTypeList(builder, mixins);
    }

    final List<DartType> implementsList = dartClass.getImplementsList();
    if (!implementsList.isEmpty()) {
      builder.append(" implements ");
      appendDartTypeList(builder, implementsList);
    }
  }

  private static void appendDartTypeList(final StringBuilder builder, final @NotNull List<DartType> dartTypes) {
    for (Iterator<DartType> iter = dartTypes.iterator(); iter.hasNext(); ) {
      appendDartType(builder, iter.next());
      if (iter.hasNext()) {
        builder.append(", ");
      }
    }
  }

  private static void appendTypeParams(final StringBuilder builder, final DartTypeParameters typeParameters) {
    if (typeParameters != null) {
      final List<DartTypeParameter> parameters = typeParameters.getTypeParameterList();
      if (!parameters.isEmpty()) {
        builder.append(LT);
        for (Iterator<DartTypeParameter> iter = parameters.iterator(); iter.hasNext(); ) {
          builder.append(iter.next().getText());
          if (iter.hasNext()) {
            builder.append(", ");
          }
        }
        builder.append(GT);
      }
    }
  }

  private static void appendFunctionSignature(final StringBuilder builder, final DartComponent function, final DartReturnType returnType) {
    final String returnString =
      returnType == null ? "dynamic" : StringUtil.escapeXmlEntities(DartPresentableUtil.buildTypeText(null, returnType, null));
    appendFunctionSignature(builder, function, returnString);
  }

  private static void appendFunctionSignature(final @NotNull StringBuilder builder,
                                              final @NotNull DartComponent function,
                                              final String returnType) {
    builder.append("<b>").append(function.getName()).append("</b>");
    if (!function.isGetter()) {
      builder.append('(');
      builder.append(StringUtil.escapeXmlEntities(
        DartPresentableUtil.getPresentableParameterList(function, new DartGenericSpecialization(), true, true, false)));
      builder.append(')');
    }
    builder.append(' ');
    builder.append(DartPresentableUtil.RIGHT_ARROW);
    builder.append(' ');
    builder.append(returnType);
  }

  /**
   * Returns the named-argument parameter identifier element when {@code offset} is on the colon or
   * inside whitespace before a value expression (e.g. {@code A(a:)} or {@code A(a:   )}), or {@code null}
   * when {@code offset} is already inside an argument value expression.
   */
  public static @Nullable PsiElement findNamedArgIdentifierAtCaret(@NotNull PsiFile psiFile, int offset) {
    final PsiElement elementAtOffset = psiFile.findElementAt(offset);
    final PsiElement prevElement = offset > 0 ? psiFile.findElementAt(offset - 1) : null;

    DartNamedArgument namedArg = PsiTreeUtil.getParentOfType(elementAtOffset, DartNamedArgument.class, false);
    if (namedArg == null && prevElement != null) {
      namedArg = PsiTreeUtil.getParentOfType(prevElement, DartNamedArgument.class, false);
    }
    if (namedArg != null) {
      final DartExpression paramRef = namedArg.getParameterReferenceExpression();
      final DartExpression valueExpr = namedArg.getExpression();
      final boolean hasRealValue = valueExpr != null && !(valueExpr instanceof PsiErrorElement) && valueExpr.getTextLength() > 0;
      if (!hasRealValue || offset < valueExpr.getTextRange().getStartOffset()) {
        return paramRef;
      }
      return findIncompleteColonNamedArg(psiFile, offset);
    }

    return findIncompleteColonNamedArg(psiFile, offset);
  }

  private static @Nullable PsiElement findIncompleteColonNamedArg(@NotNull PsiFile psiFile, int offset) {
    final PsiElement elementAtOffset = psiFile.findElementAt(offset);
    final PsiElement prevElement = offset > 0 ? psiFile.findElementAt(offset - 1) : null;

    // Handle incomplete `A(a:   )` where GrammarKit did not wrap into DartNamedArgument.
    final PsiElement anchor = prevElement != null ? prevElement : elementAtOffset;
    if (anchor == null) return null;
    if (PsiTreeUtil.getParentOfType(anchor, DartArgumentList.class, DartArguments.class) == null) return null;

    PsiElement leaf = anchor;
    if (elementAtOffset != null && offset > 0 && elementAtOffset.getTextRange().getStartOffset() == offset) {
      leaf = prevElement;
    }
    while (leaf instanceof PsiWhiteSpace || leaf instanceof PsiErrorElement) {
      leaf = PsiTreeUtil.prevLeaf(leaf, true);
    }
    if (leaf == null || leaf.getNode().getElementType() != DartTokenTypes.COLON) return null;

    PsiElement beforeColon = PsiTreeUtil.prevLeaf(leaf, true);
    while (beforeColon instanceof PsiWhiteSpace || beforeColon instanceof PsiErrorElement) {
      beforeColon = PsiTreeUtil.prevLeaf(beforeColon, true);
    }
    if (beforeColon == null || beforeColon.getNode().getElementType() != DartTokenTypes.IDENTIFIER) return null;

    final DartNamedArgument parentNamedArg = PsiTreeUtil.getParentOfType(beforeColon, DartNamedArgument.class, false);
    if (parentNamedArg != null) {
      final DartExpression paramRef = parentNamedArg.getParameterReferenceExpression();
      if (paramRef != null && PsiTreeUtil.isAncestor(paramRef, beforeColon, false)) {
        return paramRef;
      }
    }

    final DartReferenceExpression parentRef = PsiTreeUtil.getParentOfType(beforeColon, DartReferenceExpression.class, false);
    if (parentRef != null && PsiTreeUtil.getParentOfType(parentRef, DartArgumentList.class, false) != null) {
      return parentRef;
    }
    return beforeColon;
  }

  /**
   * Returns the enclosing named-argument parameter identifier whenever {@code offset} is past the {@code :}
   * of a named argument (including whitespace and partially typed value expressions such as
   * {@code A(a:)}, {@code A(a:   )}, or {@code A(a: my)}). Returns {@code null} before {@code :}.
   */
  public static @Nullable PsiElement findEnclosingNamedArgAfterColon(@NotNull PsiFile psiFile, int offset) {
    final PsiElement incomplete = findIncompleteColonNamedArg(psiFile, offset);
    if (incomplete != null && offset > incomplete.getTextRange().getEndOffset()) {
      return incomplete;
    }

    final PsiElement elementAtOffset = psiFile.findElementAt(offset);
    final PsiElement prevElement = offset > 0 ? psiFile.findElementAt(offset - 1) : null;

    DartNamedArgument namedArg = PsiTreeUtil.getParentOfType(elementAtOffset, DartNamedArgument.class, false);
    if (namedArg == null && prevElement != null) {
      namedArg = PsiTreeUtil.getParentOfType(prevElement, DartNamedArgument.class, false);
    }
    if (namedArg != null) {
      final com.intellij.lang.ASTNode colon = namedArg.getNode().findChildByType(DartTokenTypes.COLON);
      if (colon != null && offset >= colon.getTextRange().getEndOffset()) {
        return namedArg.getParameterReferenceExpression();
      }
      return null;
    }

    return null;
  }

  /**
   * Returns {@code true} when rendered Quick Doc HTML contains a doc comment body rather than only a
   * signature/type/declaration header.
   */
  public static boolean hasRenderedDocComment(@Nullable String html) {
    if (html == null || html.isBlank()) return false;
    final String trimmed = html.trim();

    // Legacy DartDocUtil format starts with <code>...</code> and appends doc body afterwards.
    if (trimmed.startsWith("<code>")) {
      final int endCode = trimmed.indexOf("</code>");
      return endCode >= 0 && !trimmed.substring(endCode + "</code>".length()).trim().isEmpty();
    }

    // LSP format puts signature in <div class='definition'>...</div> and body in <div class='content'>...</div>.
    final int contentIdx = trimmed.indexOf("class='content'");
    final int altContentIdx = contentIdx >= 0 ? contentIdx : trimmed.indexOf("class=\"content\"");
    if (altContentIdx < 0) return false;
    final int bodyStart = trimmed.indexOf('>', altContentIdx);
    if (bodyStart < 0) return false;
    String body = trimmed.substring(bodyStart + 1);
    final int bodyEnd = body.lastIndexOf("</div>");
    if (bodyEnd >= 0) {
      body = body.substring(0, bodyEnd);
    }
    body = body.trim();
    if (body.isEmpty()) return false;

    final int hrIdx = body.indexOf("<hr");
    if (hrIdx >= 0) {
      final int hrEnd = body.indexOf('>', hrIdx);
      return hrEnd >= 0 && !body.substring(hrEnd + 1).trim().isEmpty();
    }

    final String plain = StringUtil.stripHtml(body, true).trim();
    if (plain.isEmpty()) return false;
    for (String line : plain.split("\\R")) {
      final String l = line.trim();
      if (!l.isEmpty() && !l.startsWith("Type:") && !l.startsWith("Declared in ")) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns an unresolved bare identifier expression in an argument list (e.g. {@code a} in {@code A(a)} before {@code :}).
   */
  public static @Nullable DartReferenceExpression findBareArgumentIdentifierAtCaret(@NotNull PsiFile psiFile, int offset) {
    final PsiElement[] candidates = new PsiElement[]{
      psiFile.findElementAt(offset),
      offset > 0 ? psiFile.findElementAt(offset - 1) : null
    };
    for (PsiElement candidate : candidates) {
      if (candidate == null) continue;
      final DartReferenceExpression ref = PsiTreeUtil.getParentOfType(candidate, DartReferenceExpression.class, false);
      if (ref != null && ref.getParent() instanceof DartArgumentList &&
          ref.getFirstChild() == ref.getLastChild() && !ref.getText().isBlank()) {
        return ref;
      }
    }
    return null;
  }

  /**
   * Resolves a named parameter {@code paramName} on the call or constructor invocation enclosing {@code argumentContext}.
   */
  public static @Nullable PsiElement resolveNamedParameterInCall(@NotNull PsiElement argumentContext, @NotNull String paramName) {
    if (paramName.isEmpty()) return null;
    final DartArguments arguments = PsiTreeUtil.getParentOfType(argumentContext, DartArguments.class, false);
    if (arguments == null) return null;

    DartComponent callable = null;
    final PsiElement parent = arguments.getParent();
    if (parent instanceof DartCallExpression callExpr && callExpr.getExpression() instanceof DartReference ref) {
      callable = resolveCallableFromReference(ref, callExpr.getExpression().getText(), argumentContext.getContainingFile());
    }
    else if (parent instanceof DartNewExpression newExpr) {
      final DartType type = newExpr.getType();
      final DartReferenceExpression typeRef = type != null ? type.getReferenceExpression() : null;
      if (typeRef != null) {
        callable = resolveCallableFromReference(typeRef, typeRef.getText(), argumentContext.getContainingFile());
      }
    }

    if (callable == null) return null;
    final DartFormalParameterList parameterList = PsiTreeUtil.getChildOfType(callable, DartFormalParameterList.class);
    final DartOptionalFormalParameters optionalParams =
      parameterList == null ? null : parameterList.getOptionalFormalParameters();
    if (optionalParams == null) return null;

    for (DartDefaultFormalNamedParameter defaultParam : optionalParams.getDefaultFormalNamedParameterList()) {
      final DartNormalFormalParameter normalParam = defaultParam.getNormalFormalParameter();
      final DartFieldFormalParameter fieldFormal = normalParam.getFieldFormalParameter();
      if (fieldFormal != null && paramName.equals(fieldFormal.getReferenceExpression().getText())) {
        return fieldFormal;
      }
      final DartComponentName componentName = normalParam.findComponentName();
      if (componentName != null && paramName.equals(componentName.getName())) {
        return componentName;
      }
    }
    return null;
  }

  private static @Nullable DartComponent resolveCallableFromReference(@NotNull DartReference ref,
                                                                      @Nullable String fallbackText,
                                                                      @Nullable PsiFile containingFile) {
    final DartComponent targetComponent = findDartComponent(ref.resolve());
    if (targetComponent instanceof DartClass dartClass) {
      return findUnnamedConstructor(dartClass);
    }
    if (targetComponent != null) {
      return targetComponent;
    }
    return findLocalCallableByText(containingFile, fallbackText);
  }

  private static @Nullable DartComponent findLocalCallableByText(@Nullable PsiFile psiFile, @Nullable String exprText) {
    if (psiFile == null || exprText == null || exprText.isBlank()) return null;
    final String trimmed = exprText.trim();
    final int dotIdx = trimmed.indexOf('.');
    if (dotIdx > 0 && dotIdx < trimmed.length() - 1) {
      final String className = trimmed.substring(0, dotIdx);
      final String ctorName = trimmed.substring(dotIdx + 1);
      for (DartClass dartClass : PsiTreeUtil.findChildrenOfType(psiFile, DartClass.class)) {
        if (className.equals(dartClass.getName())) {
          final DartComponent namedCtor = dartClass.findNamedConstructor(ctorName);
          if (namedCtor != null) return namedCtor;
        }
      }
      return null;
    }

    for (DartClass dartClass : PsiTreeUtil.findChildrenOfType(psiFile, DartClass.class)) {
      if (trimmed.equals(dartClass.getName())) {
        return findUnnamedConstructor(dartClass);
      }
    }
    for (DartFunctionDeclarationWithBodyOrNative fn : PsiTreeUtil.findChildrenOfType(psiFile, DartFunctionDeclarationWithBodyOrNative.class)) {
      if (trimmed.equals(fn.getName())) {
        return fn;
      }
    }
    return null;
  }

  private static @Nullable DartComponent findUnnamedConstructor(@NotNull DartClass dartClass) {
    final String className = dartClass.getName();
    for (DartComponent ctor : dartClass.getConstructors()) {
      final String ctorName = ctor.getName();
      if ("new".equals(ctorName) || (className != null && className.equals(ctorName))) {
        return ctor;
      }
    }
    return null;
  }
}
