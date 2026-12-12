/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.google.dart.server.ResponseListener
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ex.ApplicationManagerEx
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.concurrency.AppExecutorUtil
import com.jetbrains.lang.dart.DartTokenTypes
import com.jetbrains.lang.dart.analyzer.DartAnalysisServerService
import com.jetbrains.lang.dart.analyzer.getDartFileInfo
import com.jetbrains.lang.dart.analyzer.getOffsetInDocument
import com.jetbrains.lang.dart.ide.completion.DartLookupObject
import com.jetbrains.lang.dart.ide.documentation.DartDocUtil
import com.jetbrains.lang.dart.logging.PluginLogger
import com.jetbrains.lang.dart.psi.DartClass
import com.jetbrains.lang.dart.psi.DartFieldFormalParameter
import com.jetbrains.lang.dart.psi.DartNormalFormalParameter
import org.dartlang.analysis.server.protocol.CompletionMode
import org.dartlang.analysis.server.protocol.CompletionSuggestion
import org.dartlang.analysis.server.protocol.CompletionSuggestionKind
import org.dartlang.analysis.server.protocol.DartLspPosition
import org.dartlang.analysis.server.protocol.ElementKind
import org.dartlang.analysis.server.protocol.Location as DasLocation
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionOptions
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.ApplyWorkspaceEditParams
import org.eclipse.lsp4j.CallHierarchyIncomingCall
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyItem
import org.eclipse.lsp4j.CallHierarchyOutgoingCall
import org.eclipse.lsp4j.CallHierarchyOutgoingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionOptions
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.ConfigurationParams
import org.eclipse.lsp4j.DefinitionParams
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentHighlight
import org.eclipse.lsp4j.DocumentRangeFormattingParams
import org.eclipse.lsp4j.DocumentHighlightParams
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.ExecuteCommandOptions
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.FileOperationFilter
import org.eclipse.lsp4j.FileOperationOptions
import org.eclipse.lsp4j.FileOperationPattern
import org.eclipse.lsp4j.FileOperationPatternKind
import org.eclipse.lsp4j.FileOperationsServerCapabilities
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.InlayHint
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.LocationLink
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.SemanticTokens
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.SemanticTokensWithRegistrationOptions
import org.eclipse.lsp4j.ReferenceParams
import org.eclipse.lsp4j.RenameFilesParams
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.SignatureHelp
import org.eclipse.lsp4j.SignatureHelpOptions
import org.eclipse.lsp4j.SignatureHelpParams
import org.eclipse.lsp4j.SymbolInformation
import org.eclipse.lsp4j.TextDocumentPositionParams
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.TypeDefinitionParams
import org.eclipse.lsp4j.TypeHierarchyItem
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import org.eclipse.lsp4j.TypeHierarchySupertypesParams
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.WorkspaceServerCapabilities
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageClientAware
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.lang.reflect.Type
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DartBridgeLspServer acts as a lightweight translation bridge between the JetBrains LSP client
 * (which expects a standard LSP server) and the legacy Dart Analysis Server (DAS) running in legacy mode.
 *
 * ## Request Flow
 * When the JetBrains client sends an LSP request (e.g., [hover]), the bridge intercepts it,
 * wraps it in a legacy DAS `lsp.handle` request, and forwards it to the existing DAS instance.
 * When DAS responds, the bridge extracts the nested LSP response and completes the future returned to the client.
 *
 * ## Migration Strategy: Shared vs LSP-Only Handlers
 * DAS contains two sets of LSP handlers:
 * 1. **Shared Handlers** (e.g., Hover, Formatting): These are registered in DAS even when running in legacy mode.
 *    We can forward these requests directly to DAS via `lsp.handle`.
 * 2. **LSP-Only Handlers** (e.g., Go to Definition, Completion): These are NOT registered in legacy DAS.
 *    If we forward them, DAS will return `MethodNotFound`. To support these, the bridge must manually
 *    intercept the LSP request, translate it to a legacy DAS request (e.g., `analysis.getNavigation` for Definition),
 *    and translate the legacy response back to LSP classes.
 *
 * ## Document Synchronization
 * Standard LSP document sync notifications ([didOpen], [didChange], [didClose]) are ignored in this bridge.
 * The legacy Dart plugin already handles robust file content synchronization via `analysis.updateContent`.
 * Since DAS shares the same in-memory overlay filesystem between legacy and LSP handlers, the shared LSP handlers
 * (like Hover) will automatically see the up-to-date content synced by the legacy plugin.
 * To ensure the server is fully up to date before processing a request, we also explicitly call
 * `das.updateFilesContent()` before forwarding any client request.
 */
class DartBridgeLspServer(private val project: Project) : DartLanguageServer, TextDocumentService, WorkspaceService,
    LanguageClientAware {
    companion object {
        private val logger = PluginLogger.createLogger(DartBridgeLspServer::class.java)
        private val TEXT_EDIT_LIST_TYPE = object : TypeToken<List<TextEdit>>() {}.type
        private const val LSP_MESSAGE_KEY = "lspMessage"
        private const val LSP_NOTIFICATION_KEY = "lspNotification"
        private const val LSP_NOTIFICATION_EVENT = "lsp.notification"
        private const val LSP_RESPONSE_KEY = "lspResponse"
        private const val JSONRPC_VERSION = "2.0"
        private const val DEFAULT_LEGEND_TIMEOUT_MS = 3_000L
        private const val NAMED_ARG_DATA_KEY = "__dartBridgeNamedArg"
        private const val CTOR_DOC_DATA_KEY = "__dartBridgeCtorDoc"
        private const val NAMED_ARG_SUGGESTIONS_MAX_RESULTS = 500
        
        // We use a JSON handler with default lsp4j configuration to serialize/deserialize lsp4j objects.
        private val JSON_HANDLER = MessageJsonHandler(mapOf())
        private val GSON: Gson = JSON_HANDLER.gson
    }

    private data class CompletionPositionContext(val uri: String, val line: Int, val character: Int)
    private data class ConstructorDocContext(
        val position: CompletionPositionContext,
        val classData: JsonElement?,
        val classDoc: String?,
    )
    private data class HoverNamedArgInspection(
        val effectiveParams: HoverParams,
        val fallbackFile: VirtualFile?,
        val fallbackOffset: Int,
        val fallbackParamName: String?,
    )
    private data class CachedCompletionSuggestions(
        val filePath: String,
        val offset: Int,
        val modStamp: Long,
        val suggestions: List<CompletionSuggestion>,
    )
    private data class PsiNamedArgDetails(
        val isRequired: Boolean,
        val containingClass: String?,
        val docText: String?,
    )

    @Volatile
    private var lastSuggestionsCache: CachedCompletionSuggestions? = null
    private val dasSuggestionsLock = Any()

    // Overridable in tests.
    internal var fetchCompletionSuggestions2: (VirtualFile, Int) -> List<CompletionSuggestion>? = { file, offset ->
        das.completion_getSuggestions2(file, offset, NAMED_ARG_SUGGESTIONS_MAX_RESULTS, CompletionMode.BASIC, 1)?.mySuggestions
    }

    @Volatile
    private var client: LanguageClient? = null
    @Volatile
    private var initialized: Boolean = false
    private val lifecycleLock = Any()
    private val stopped = AtomicBoolean(false)
    internal val isStopped: Boolean
        get() = stopped.get()
    internal val isClientConnected: Boolean
        get() = client != null
    private val pendingRequests = ConcurrentHashMap<String, PendingRequest<*>>()
    @Volatile
    var isSemanticTokensAdvertised: Boolean = false
        private set
    @Volatile
    private var dasMessageListener: ResponseListener? = null

    private val das: DartAnalysisServerService
        get() = DartAnalysisServerService.getInstance(project)

    init {
        setupDasMessageListener()
    }

    override fun connect(client: LanguageClient) {
        this.client = client
        logger.info("Connected to LanguageClient")
    }

    /**
     * Sets up a listener on the legacy Dart Analysis Server (DAS) to intercept messages
     * (responses, notifications, and reverse requests) containing LSP payloads.
     */
    private fun setupDasMessageListener() {
        val listener = ResponseListener { rawMessage ->
            // Intercept only those messages that contain LSP payload keys.
            if (!rawMessage.contains(LSP_MESSAGE_KEY) && !rawMessage.contains(LSP_RESPONSE_KEY) && !rawMessage.contains(LSP_NOTIFICATION_KEY)) {
                return@ResponseListener
            }

            try {
                val jsonObject = JsonParser.parseString(rawMessage).asJsonObject
                handleDasMessage(jsonObject)
            } catch (e: Exception) {
                logger.error("Error handling DAS message", e)
            }
        }
        this.dasMessageListener = listener
        das.addResponseListener(listener)
    }

    /**
     * Processes raw JSON messages from the Dart Analysis Server.
     * Depending on the payload, it either:
     * 1. Forwards server-initiated messages (e.g. publishDiagnostics, applyEdit) directly to the LSP client.
     * 2. Resolves matching pending request futures for client-initiated requests (e.g. hover, codeAction).
     */
    private fun handleDasMessage(jsonObject: JsonObject) {
        val idElement = jsonObject.get("id")
        val topLevelId = if (idElement != null && idElement.isJsonPrimitive) idElement.asString else null

        // Check if it's a server-initiated notification or request from DAS.
        if (jsonObject.has("params")) {
            val params = jsonObject.get("params").asJsonObject
            val msgObj = when {
                params.has(LSP_NOTIFICATION_KEY) -> params.get(LSP_NOTIFICATION_KEY).asJsonObject
                params.has(LSP_MESSAGE_KEY) -> params.get(LSP_MESSAGE_KEY).asJsonObject
                else -> null
            }
            if (msgObj != null) {
                val method = msgObj.getAsJsonPrimitive("method")?.asString
                if (method != null) {
                    // Forward server message to client.
                    forwardServerMessageToClient(topLevelId, method, msgObj)
                }
                return
            }
        }

        // Check if it's a response to a client-initiated request.
        if (topLevelId != null) {
            handlePendingRequestResponse(topLevelId, jsonObject)
        }
    }

    private fun handlePendingRequestResponse(topLevelId: String, jsonObject: JsonObject) {
        val pending = pendingRequests.remove(topLevelId) ?: return
        val topLevelError = jsonObject.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
        if (topLevelError != null) {
            pending.completeExceptionally(topLevelError)
            return
        }

        val lspResponse = jsonObject.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get(LSP_RESPONSE_KEY)?.takeIf { it.isJsonObject }?.asJsonObject

        val lspError = lspResponse?.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
        if (lspError != null) {
            pending.completeExceptionally(lspError)
        } else {
            pending.complete(lspResponse?.get("result"))
        }
    }

    private fun forwardServerMessageToClient(dasRequestId: String?, method: String, msgObj: JsonObject) {
        try {
            if (method == "workspace/configuration") {
                handleWorkspaceConfiguration(this.client, dasRequestId, msgObj)
                return
            }
            if (method == "workspace/applyEdit") {
                handleApplyEdit(this.client, dasRequestId, msgObj)
                return
            }
            val client = this.client ?: return
            // Parse and forward notifications/requests to the LSP client proxy using lsp4j.
            when (method) {
                "textDocument/publishDiagnostics" -> handlePublishDiagnostics(client, msgObj)
                "dart/textDocument/publishClosingLabels" -> handlePublishClosingLabels(client, msgObj)
                else -> logger.debug("Ignored notification/request from DAS: $method")
            }
        } catch (e: Exception) {
            logger.error("Failed to forward server message for method: $method", e)
        }
    }

    private fun handlePublishDiagnostics(client: LanguageClient, msgObj: JsonObject) {
        val paramsObj = msgObj.get("params")
        val params = GSON.fromJson(paramsObj, PublishDiagnosticsParams::class.java)
        client.publishDiagnostics(params)
    }

    private fun handlePublishClosingLabels(client: LanguageClient, msgObj: JsonObject) {
        val paramsObj = msgObj.get("params")
        val params = GSON.fromJson(paramsObj, DartPublishClosingLabelsParams::class.java) ?: return
        if (client is DartLanguageClient) {
            client.publishClosingLabels(params)
        }
    }

    private fun handleApplyEdit(client: LanguageClient?, dasRequestId: String?, msgObj: JsonObject) {
        val paramsObj = msgObj.get("params")
        val params = try {
            GSON.fromJson(paramsObj, ApplyWorkspaceEditParams::class.java)
        } catch (e: Throwable) {
            logger.warn("Failed to parse workspace/applyEdit params", e)
            null
        }
        val lspId = msgObj.get("id")

        val future = if (!stopped.get() && client != null && params != null) {
            try {
                client.applyEdit(params)
            } catch (e: Throwable) {
                CompletableFuture.failedFuture(e)
            }
        } else {
            CompletableFuture.failedFuture(IllegalStateException("LSP Client is not available"))
        }

        future.whenComplete { response, error ->
            if (dasRequestId != null) {
                val lspResponse = JsonObject().apply {
                    addProperty("jsonrpc", JSONRPC_VERSION)
                    if (lspId != null) {
                        add("id", lspId)
                    }
                    if (error != null) {
                        val errorObj = JsonObject().apply {
                            addProperty("code", -32603)
                            addProperty("message", error.message ?: "Internal error")
                        }
                        add("error", errorObj)
                    } else {
                        add("result", GSON.toJsonTree(response))
                    }
                }
                val legacyResponse = JsonObject().apply {
                    addProperty("id", dasRequestId)
                    add("result", JsonObject().apply {
                        add(LSP_RESPONSE_KEY, lspResponse)
                    })
                }
                try {
                    das.sendResponse(legacyResponse)
                } catch (e: Exception) {
                    logger.error("Failed to send applyEdit response to DAS", e)
                }
            }
        }
    }

    private fun handleWorkspaceConfiguration(client: LanguageClient?, dasRequestId: String?, msgObj: JsonObject) {
        val paramsObj = msgObj.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
        val rawItemsCount = paramsObj?.get("items")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
        val parsedParams = if (paramsObj != null) {
            try {
                GSON.fromJson(paramsObj, ConfigurationParams::class.java)
            } catch (e: Exception) {
                logger.warn("Failed to parse workspace/configuration params; falling back to null entries", e)
                null
            }
        } else {
            null
        }
        val items = parsedParams?.items
        val itemCount = items?.size ?: rawItemsCount
        val lspId = msgObj.get("id")
        val future = if (!stopped.get() && client != null && parsedParams != null) {
            parsedParams.items = items ?: emptyList()
            try {
                client.configuration(parsedParams)
            } catch (e: Throwable) {
                CompletableFuture.failedFuture(e)
            }
        } else {
            CompletableFuture.completedFuture(null)
        }
        future.whenComplete { response, error ->
            if (dasRequestId != null) {
                if (error != null) {
                    logger.warn("Error computing workspace/configuration; falling back to null entries", error)
                }
                // The server blocks its initialization until it gets an answer, and the LSP protocol
                // expects one result per requested section in the same order (null for unknown sections).
                val resultArray = JsonArray()
                for (i in 0 until itemCount) {
                    val itemConfig = if (error == null && response != null && i < response.size) response[i] else null
                    resultArray.add(if (itemConfig != null) GSON.toJsonTree(itemConfig) else JsonNull.INSTANCE)
                }
                val lspResponse = JsonObject().apply {
                    addProperty("jsonrpc", JSONRPC_VERSION)
                    if (lspId != null) {
                        add("id", lspId)
                    }
                    add("result", resultArray)
                }
                val legacyResponse = JsonObject().apply {
                    addProperty("id", dasRequestId)
                    add("result", JsonObject().apply {
                        add(LSP_RESPONSE_KEY, lspResponse)
                    })
                }
                try {
                    das.sendResponse(legacyResponse)
                } catch (e: Exception) {
                    logger.error("Failed to send workspace/configuration response to DAS", e)
                }
            }
        }
    }

    private fun shuttingDownException(): ResponseErrorException =
        ResponseErrorException(ResponseError(ResponseErrorCode.RequestCancelled, "LSP bridge is shutting down", null))

    fun stop() {
        stop(asyncCancelOnEdt = true)
    }

    private fun stop(asyncCancelOnEdt: Boolean) {
        val wasInitialized: Boolean
        val wasSemanticTokensAdvertised: Boolean
        synchronized(lifecycleLock) {
            if (!stopped.compareAndSet(false, true)) return
            dasMessageListener?.let {
                das.removeResponseListener(it)
                dasMessageListener = null
            }
            client = null
            wasInitialized = initialized
            initialized = false
            wasSemanticTokensAdvertised = isSemanticTokensAdvertised
            isSemanticTokensAdvertised = false
        }
        val pendingToCancel = pendingRequests.values.toList()
        pendingRequests.clear()
        if (pendingToCancel.isNotEmpty()) {
            val cancelAll = Runnable { pendingToCancel.forEach { it.future.cancel(true) } }
            val app = ApplicationManager.getApplication()
            if (asyncCancelOnEdt && app != null && app.isDispatchThread) {
                app.executeOnPooledThread(cancelAll)
            } else {
                cancelAll.run()
            }
        }
        if (wasInitialized) {
            das.updateClientCapabilities(false)
        }
        if (wasSemanticTokensAdvertised) {
            das.setSemanticTokensAdvertised(false)
        }
    }

    // --- LanguageServer Implementation ---

    // Overridable in tests.
    internal var isLspHighlightingEnabled: () -> Boolean = { DartAnalysisServerService.isLspHighlightingEnabled(project) }
    internal var legendTimeoutMs: Long = DEFAULT_LEGEND_TIMEOUT_MS

    override fun initialize(params: InitializeParams): CompletableFuture<InitializeResult> {
        synchronized(lifecycleLock) {
            if (stopped.get()) {
                return CompletableFuture.failedFuture(shuttingDownException())
            }
            logger.info("Initialize called")
            initialized = true
        }
        das.updateClientCapabilities(true)
        if (stopped.get()) {
            if (!project.isDisposed) {
                das.updateClientCapabilities()
            }
            return CompletableFuture.failedFuture(shuttingDownException())
        }
        val legendFuture = das.semanticTokensLegendFuture
        val legendCompletableFuture = when {
            !isLspHighlightingEnabled() -> CompletableFuture.completedFuture(null)
            legendFuture.isDone -> CompletableFuture.completedFuture(das.semanticTokensLegend)
            das.isServerProcessActive -> legendFuture.copy().completeOnTimeout(null, legendTimeoutMs, TimeUnit.MILLISECONDS)
            else -> CompletableFuture.completedFuture(null)
        }

        return legendCompletableFuture.thenApply { serverLegend ->
            val capabilities = ServerCapabilities().apply {
                setHoverProvider(true)
                setDefinitionProvider(true)
                setTypeDefinitionProvider(true)
                setImplementationProvider(true)
                setDocumentHighlightProvider(true)
                setInlayHintProvider(true)
                setTypeHierarchyProvider(true)
                setCallHierarchyProvider(true)
                setReferencesProvider(true)
                setDocumentFormattingProvider(true)
                setDocumentRangeFormattingProvider(true)
                setDocumentSymbolProvider(true)
                setCompletionProvider(CompletionOptions(true, listOf(".", "=", "'", "\"", "/", "@", ":")))
                if (serverLegend != null) {
                    setSemanticTokensProvider(SemanticTokensWithRegistrationOptions().apply {
                        legend = serverLegend
                        setFull(true)
                        setRange(false)
                    })
                }
                val fileOperationsCaps = FileOperationsServerCapabilities().apply {
                    willRename = FileOperationOptions(
                        listOf(
                            FileOperationFilter(
                                FileOperationPattern("**/*.dart").apply { matches = FileOperationPatternKind.File },
                                "file"
                            ),
                            FileOperationFilter(
                                FileOperationPattern("**/*").apply { matches = FileOperationPatternKind.Folder },
                                "file"
                            )
                        )
                    )
                }
                workspace = WorkspaceServerCapabilities().apply {
                    fileOperations = fileOperationsCaps
                }
                setCodeActionProvider(
                    CodeActionOptions(
                        listOf(
                            CodeActionKind.QuickFix,
                            CodeActionKind.Refactor,
                            CodeActionKind.Source,
                            CodeActionKind.SourceOrganizeImports,
                        )
                    )
                )
                setExecuteCommandProvider(ExecuteCommandOptions())
                // Include "," in triggerCharacters (not only retriggerCharacters) because
                // LspServerImpl.getSignatureHelpTriggerCharacters only inspects triggerCharacters.
                signatureHelpProvider = SignatureHelpOptions(listOf("(", ","), listOf(","))
                // Add other capabilities as we support them.
            }
            val advertised = serverLegend != null
            synchronized(lifecycleLock) {
                if (stopped.get()) {
                    throw shuttingDownException()
                }
                isSemanticTokensAdvertised = advertised
            }
            das.setSemanticTokensAdvertised(advertised)
            if (stopped.get()) {
                val currentAdvertised = !project.isDisposed && project.serviceIfCreated<DartBridgeLspServerManager>()?.isSemanticTokensAdvertised == true
                das.isSemanticTokensAdvertised = currentAdvertised
                throw shuttingDownException()
            }
            InitializeResult(capabilities)
        }
    }

    override fun initialized(params: InitializedParams) {
        logger.info("Initialized called")
    }

    override fun shutdown(): CompletableFuture<Any> {
        logger.info("Shutdown called")
        stop(asyncCancelOnEdt = false)
        return CompletableFuture.completedFuture(null)
    }

    override fun exit() {
        logger.info("Exit called")
    }

    override fun getTextDocumentService(): TextDocumentService = this
    override fun getWorkspaceService(): WorkspaceService = this

    // --- TextDocumentService Implementation ---

    override fun hover(params: HoverParams): CompletableFuture<Hover> {
        val inspection = inspectHoverNamedArg(params)
        val rawFuture = forwardRequest("textDocument/hover", inspection.effectiveParams, Hover::class.java)
        val resultFuture = CompletableFuture<Hover>()
        resultFuture.whenComplete { _, _ ->
            if (resultFuture.isCancelled) {
                rawFuture.cancel(true)
            }
        }
        rawFuture.whenComplete { hover, error ->
            val rootError = (error as? CompletionException)?.cause ?: error
            if (rawFuture.isCancelled || rootError is CancellationException) {
                resultFuture.cancel(false)
                return@whenComplete
            }
            if (error != null) {
                resultFuture.completeExceptionally(error)
                return@whenComplete
            }
            if (hover != null && !isInvalidTypeHover(hover)) {
                resultFuture.complete(hover)
                return@whenComplete
            }
            val fallbackFile = inspection.fallbackFile
            val fallbackParamName = inspection.fallbackParamName
            if (fallbackFile == null || fallbackParamName.isNullOrBlank()) {
                resultFuture.complete(hover)
                return@whenComplete
            }
            AppExecutorUtil.getAppExecutorService().execute {
                if (resultFuture.isCancelled) return@execute
                try {
                    val fallback = runCatching {
                        buildNamedArgHover(fallbackFile, inspection.fallbackOffset, fallbackParamName)
                    }.onFailure { e ->
                        logger.info("Failed to resolve fallback hover for named argument $fallbackParamName: ${e.message}")
                    }.getOrNull()
                    resultFuture.complete(fallback ?: hover)
                } catch (t: Throwable) {
                    resultFuture.completeExceptionally(t)
                }
            }
        }
        return resultFuture
    }

    // Note: We advertise linkSupport: true in server.setClientCapabilities (see RequestUtilities.java)
    // so DAS is guaranteed to return List<LocationLink> for textDocument/definition.
    override fun definition(params: DefinitionParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> {
        val type = object : TypeToken<List<LocationLink>>() {}.type
        return forwardRequest<List<LocationLink>>("textDocument/definition", params, type).thenApply { links ->
            Either.forRight(links ?: emptyList())
        }
    }

    override fun typeDefinition(params: TypeDefinitionParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> {
        val type = object : TypeToken<List<LocationLink>>() {}.type
        return forwardRequest<List<LocationLink>>("textDocument/typeDefinition", params, type).thenApply { links ->
            Either.forRight(links ?: emptyList())
        }
    }

    // The shared DAS implementation handler returns Locations (not definition's negotiated LocationLinks).
    // It is available by Dart 3.4.0; no recent-SDK gate is needed.
    override fun implementation(params: ImplementationParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> {
        val type = object : TypeToken<List<Location>>() {}.type
        return forwardRequest<List<Location>>("textDocument/implementation", params, type).thenApply { locations ->
            Either.forLeft(locations ?: emptyList())
        }
    }

    override fun completion(params: CompletionParams): CompletableFuture<Either<List<CompletionItem>, CompletionList>> {
        return forwardRequest("textDocument/completion", params, CompletionList::class.java).thenApply { list ->
            val completionList = list ?: CompletionList(false, emptyList())
            val items = completionList.items
            if (!items.isNullOrEmpty()) {
                for (item in items) {
                    normalizeCompletionDocumentation(item)
                }
                if (completionList.itemDefaults?.data == null) {
                    tagCustomDocItems(items, params)
                }
            }
            Either.forRight<List<CompletionItem>, CompletionList>(completionList)
        }.exceptionally { e ->
            logger.info("textDocument/completion failed: ${e.message}")
            Either.forRight<List<CompletionItem>, CompletionList>(CompletionList(false, emptyList()))
        }
    }

    override fun resolveCompletionItem(unresolved: CompletionItem): CompletableFuture<CompletionItem> {
        val namedArgCtx = extractPositionContext(unresolved.data, NAMED_ARG_DATA_KEY)
        if (namedArgCtx != null) {
            // Strip synthetic marker so it is never leaked or forwarded to DAS.
            unresolved.data = null
            if (unresolved.documentation != null) {
                normalizeCompletionDocumentation(unresolved)
                return CompletableFuture.completedFuture(unresolved)
            }
            return CompletableFuture.supplyAsync({
                try {
                    enrichNamedArgumentDocumentation(unresolved, namedArgCtx)
                } catch (e: Exception) {
                    logger.info("Failed to enrich named-argument documentation for ${unresolved.label}: ${e.message}")
                }
                unresolved
            }, AppExecutorUtil.getAppExecutorService())
        }

        val ctorDocCtx = extractConstructorDocContext(unresolved.data)
        if (ctorDocCtx != null) {
            // Strip synthetic marker so it is never leaked or forwarded to DAS.
            unresolved.data = null
            if (unresolved.documentation != null) {
                normalizeCompletionDocumentation(unresolved)
                return CompletableFuture.completedFuture(unresolved)
            }
            return resolveSyntheticConstructorDocumentation(unresolved, ctorDocCtx)
        }

        return forwardRequest("completionItem/resolve", unresolved, CompletionItem::class.java).thenCompose { resolved ->
            val item = resolved ?: unresolved
            if (item.documentation != null) {
                normalizeCompletionDocumentation(item)
                return@thenCompose CompletableFuture.completedFuture(item)
            }
            if (item.kind == CompletionItemKind.Constructor) {
                return@thenCompose fallbackResolveConstructorClassDoc(item).thenApply { enriched ->
                    normalizeCompletionDocumentation(enriched)
                    enriched
                }
            }
            CompletableFuture.completedFuture(item)
        }.exceptionally { e ->
            logger.info("completionItem/resolve failed: ${e.message}")
            unresolved
        }
    }

    private fun tagCustomDocItems(items: List<CompletionItem>, params: CompletionParams) {
        val classItemsByName = items
            .filter { it.kind == CompletionItemKind.Class && !it.label.isNullOrBlank() }
            .associateBy { it.label }

        for (item in items) {
            if (isNamedArgumentCandidate(item)) {
                item.data = createPositionContextData(NAMED_ARG_DATA_KEY, params)
            } else if (isConstructorDocCandidate(item)) {
                val className = item.label?.substringBefore('.')?.takeIf { it.isNotBlank() }
                val siblingClass = className?.let { classItemsByName[it] }
                item.data = createConstructorDocContextData(params, siblingClass)
            }
        }
    }

    private fun isNamedArgumentCandidate(item: CompletionItem): Boolean {
        if (item.documentation != null || item.data != null) return false
        return item.label?.trimEnd()?.endsWith(":") == true || item.filterText?.trimEnd()?.endsWith(":") == true
    }

    private fun isConstructorDocCandidate(item: CompletionItem): Boolean {
        return item.kind == CompletionItemKind.Constructor && item.documentation == null && item.data == null
    }

    private fun createPositionContextObject(params: CompletionParams): JsonObject = JsonObject().apply {
        addProperty("uri", params.textDocument.uri)
        addProperty("line", params.position.line)
        addProperty("character", params.position.character)
    }

    private fun createPositionContextData(key: String, params: CompletionParams): JsonObject {
        return JsonObject().apply {
            add(key, createPositionContextObject(params))
        }
    }

    private fun createConstructorDocContextData(params: CompletionParams, siblingClass: CompletionItem?): JsonObject {
        val ctxObj = createPositionContextObject(params)
        siblingClass?.data?.let { data ->
            val dataTree = data as? JsonElement ?: runCatching { GSON.toJsonTree(data) }.getOrNull()
            if (dataTree != null && !dataTree.isJsonNull) {
                ctxObj.add("classData", dataTree)
            }
        }
        extractRawDocumentationText(siblingClass?.documentation)?.let { doc ->
            ctxObj.addProperty("classDoc", doc)
        }
        return JsonObject().apply {
            add(CTOR_DOC_DATA_KEY, ctxObj)
        }
    }

    private fun toJsonObject(data: Any?): JsonObject? = when (data) {
        is JsonObject -> data
        is Map<*, *> -> runCatching { GSON.toJsonTree(data).asJsonObject }.getOrNull()
        else -> null
    }

    private fun extractPositionContext(data: Any?, key: String): CompletionPositionContext? {
        val jsonObj = toJsonObject(data) ?: return null
        val ctxObj = jsonObj.getAsJsonObject(key) ?: return null
        return parsePositionContext(ctxObj)
    }

    private fun parsePositionContext(ctxObj: JsonObject): CompletionPositionContext? {
        val uri = ctxObj.get("uri")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val line = ctxObj.get("line")?.takeIf { it.isJsonPrimitive }?.asInt ?: return null
        val character = ctxObj.get("character")?.takeIf { it.isJsonPrimitive }?.asInt ?: return null
        return CompletionPositionContext(uri, line, character)
    }

    private fun extractConstructorDocContext(data: Any?): ConstructorDocContext? {
        val jsonObj = toJsonObject(data) ?: return null
        val ctxObj = jsonObj.getAsJsonObject(CTOR_DOC_DATA_KEY) ?: return null
        val pos = parsePositionContext(ctxObj) ?: return null
        val classData = ctxObj.get("classData")?.takeIf { !it.isJsonNull }
        val classDoc = ctxObj.get("classDoc")?.takeIf { it.isJsonPrimitive }?.asString
        return ConstructorDocContext(pos, classData, classDoc)
    }

    private fun fetchSuggestions2Cached(vFile: VirtualFile, offset: Int, modStamp: Long): List<CompletionSuggestion>? {
        return synchronized(dasSuggestionsLock) {
            val cached = lastSuggestionsCache
            if (cached != null &&
                cached.filePath == vFile.path &&
                cached.offset == offset &&
                cached.modStamp == modStamp
            ) {
                cached.suggestions
            } else {
                runReadAction {
                    das.updateFilesContent()
                }
                val fetched = fetchCompletionSuggestions2(vFile, offset)
                val result = if (fetched.isNullOrEmpty()) {
                    Thread.sleep(50)
                    fetchCompletionSuggestions2(vFile, offset) ?: fetched
                } else {
                    fetched
                }
                if (!result.isNullOrEmpty()) {
                    lastSuggestionsCache = CachedCompletionSuggestions(vFile.path, offset, modStamp, result)
                }
                result
            }
        }
    }

    private fun resolveFileOffsetAndModStamp(uri: String, line: Int, character: Int): Triple<VirtualFile, Int, Long>? {
        val vFile = resolveVirtualFile(uri) ?: return null
        return runReadAction {
            val document = FileDocumentManager.getInstance().getDocument(vFile) ?: return@runReadAction null
            val resolvedOffset = getOffsetInDocument(document, DartLspPosition(line, character))
                ?: document.textLength.coerceAtLeast(0)
            Triple(vFile, resolvedOffset, document.modificationStamp)
        }
    }

    private fun enrichNamedArgumentDocumentation(item: CompletionItem, ctx: CompletionPositionContext) {
        val (vFile, offset, modStamp) = resolveFileOffsetAndModStamp(ctx.uri, ctx.line, ctx.character) ?: return
        val targetName = (item.filterText ?: item.label)
            ?.trimEnd()
            ?.removeSuffix(":")
            ?.trim()
            .orEmpty()
        if (targetName.isEmpty()) return

        val suggestions = fetchSuggestions2Cached(vFile, offset, modStamp)
        val suggestion = findNamedArgSuggestion(suggestions, targetName)
        val psiDetails = suggestion?.element?.location?.let { location ->
            runReadAction { resolvePsiNamedArgDetails(location, suggestion.relevance) }
        }

        val markdown = buildNamedArgMarkdown(item.detail, suggestion, targetName, psiDetails) ?: return
        item.documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, markdown))
    }

    private fun findNamedArgSuggestion(
        suggestions: List<CompletionSuggestion>?,
        targetName: String,
    ): CompletionSuggestion? = suggestions?.firstOrNull { s ->
        CompletionSuggestionKind.NAMED_ARGUMENT == s.kind &&
            (s.parameterName == targetName ||
                s.completion?.trimEnd()?.removeSuffix(":")?.trim() == targetName)
    }

    private fun resolveSyntheticConstructorDocumentation(
        item: CompletionItem,
        ctx: ConstructorDocContext,
    ): CompletableFuture<CompletionItem> {
        return CompletableFuture.supplyAsync({
            runCatching {
                resolveLocalOrDasConstructorDoc(item, ctx.position)
            }.onFailure { e ->
                logger.info("Failed to resolve constructor documentation for ${item.label}: ${e.message}")
            }.getOrNull()
        }, AppExecutorUtil.getAppExecutorService()).thenCompose { docText ->
            if (!docText.isNullOrBlank()) {
                item.documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, docText))
                normalizeCompletionDocumentation(item)
                return@thenCompose CompletableFuture.completedFuture(item)
            }
            if (!ctx.classDoc.isNullOrBlank()) {
                item.documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, ctx.classDoc))
                normalizeCompletionDocumentation(item)
                return@thenCompose CompletableFuture.completedFuture(item)
            }
            val classData = ctx.classData ?: return@thenCompose CompletableFuture.completedFuture(item)
            val className = item.label?.substringBefore('.')?.takeIf { it.isNotBlank() }
                ?: return@thenCompose CompletableFuture.completedFuture(item)
            val classItem = CompletionItem(className).apply {
                kind = CompletionItemKind.Class
                data = classData
            }
            forwardRequest("completionItem/resolve", classItem, CompletionItem::class.java).thenApply { resolvedClass ->
                val resolvedDoc = extractRawDocumentationText(resolvedClass?.documentation)
                if (!resolvedDoc.isNullOrBlank()) {
                    item.documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, resolvedDoc))
                    normalizeCompletionDocumentation(item)
                }
                item
            }.exceptionally { item }
        }
    }

    private fun fallbackResolveConstructorClassDoc(item: CompletionItem): CompletableFuture<CompletionItem> {
        val dataObj = toJsonObject(item.data)
        val ref = dataObj?.get("ref")?.takeIf { it.isJsonPrimitive }?.asString
        val parts = ref?.split(';')
        if (dataObj != null && parts != null && parts.size >= 3) {
            val className = parts[1].takeIf { it.isNotBlank() } ?: item.label?.substringBefore('.')
            if (!className.isNullOrBlank()) {
                val classData = dataObj.deepCopy().apply {
                    addProperty("ref", "${parts[0]};${parts[1]}")
                }
                val classItem = CompletionItem(className).apply {
                    kind = CompletionItemKind.Class
                    data = classData
                }
                return forwardRequest("completionItem/resolve", classItem, CompletionItem::class.java).thenApply { resolvedClass ->
                    val resolvedDoc = extractRawDocumentationText(resolvedClass?.documentation)
                    if (!resolvedDoc.isNullOrBlank()) {
                        item.documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, resolvedDoc))
                    }
                    item
                }.exceptionally { item }
            }
        }
        return CompletableFuture.completedFuture(item)
    }

    private fun resolveLocalOrDasConstructorDoc(item: CompletionItem, ctx: CompletionPositionContext): String? {
        val label = item.label?.trim().orEmpty()
        if (label.isEmpty()) return null
        val className = label.substringBefore('.')
        val ctorName = if (label.contains('.')) label.substringAfter('.') else ""

        val fileState = resolveFileOffsetAndModStamp(ctx.uri, ctx.line, ctx.character)
        if (fileState != null) {
            val (vFile, offset, modStamp) = fileState
            val suggestions = fetchSuggestions2Cached(vFile, offset, modStamp)
            if (!suggestions.isNullOrEmpty()) {
                val ctorSuggestion = suggestions.firstOrNull { s ->
                    s.element?.kind == ElementKind.CONSTRUCTOR &&
                        (s.completion == label || s.element?.name == label || (ctorName.isNotEmpty() && s.element?.name == ctorName))
                }
                val ctorDoc = ctorSuggestion?.docComplete?.takeIf { it.isNotBlank() }
                    ?: ctorSuggestion?.docSummary?.takeIf { it.isNotBlank() }
                    ?: ctorSuggestion?.element?.location?.let { loc ->
                        runReadAction { resolveComponentOrClassDocAtLocation(loc, fallbackToEnclosingClass = true) }
                    }
                if (!ctorDoc.isNullOrBlank()) return ctorDoc

                val classSuggestion = suggestions.firstOrNull { s ->
                    (s.element?.kind == ElementKind.CLASS || s.element?.kind == ElementKind.CLASS_TYPE_ALIAS) &&
                        (s.completion == className || s.element?.name == className)
                }
                val classDoc = classSuggestion?.docComplete?.takeIf { it.isNotBlank() }
                    ?: classSuggestion?.docSummary?.takeIf { it.isNotBlank() }
                    ?: classSuggestion?.element?.location?.let { loc ->
                        runReadAction { resolveComponentOrClassDocAtLocation(loc, fallbackToEnclosingClass = false) }
                    }
                if (!classDoc.isNullOrBlank()) return classDoc
            }

            val localPsiDoc = runReadAction {
                val psiFile = PsiManager.getInstance(project).findFile(vFile) ?: return@runReadAction null
                val dartClass = PsiTreeUtil.findChildrenOfType(psiFile, DartClass::class.java)
                    .firstOrNull { it.name == className } ?: return@runReadAction null
                val ctor = dartClass.constructors.firstOrNull { c ->
                    if (ctorName.isEmpty()) c.name == className || c.name == "new"
                    else c.name == ctorName
                }
                ctor?.let { DartDocUtil.getDocumentationText(it) }?.takeIf { it.isNotBlank() }
                    ?: DartDocUtil.getDocumentationText(dartClass)?.takeIf { it.isNotBlank() }
            }
            if (!localPsiDoc.isNullOrBlank()) return localPsiDoc
        }

        return null
    }

    private fun resolveComponentOrClassDocAtLocation(
        location: DasLocation,
        fallbackToEnclosingClass: Boolean,
    ): String? {
        val filePathOrUri = location.file ?: return null
        val targetFile = resolveVirtualFile(filePathOrUri) ?: return null
        val psiFile = PsiManager.getInstance(project).findFile(targetFile) ?: return null
        val convertedOffset = das.getConvertedOffset(targetFile, location.offset)
        val elementAtOffset = psiFile.findElementAt(convertedOffset)
        val component = DartDocUtil.findDartComponent(elementAtOffset)
        val directDoc = component?.let { DartDocUtil.getDocumentationText(it) }?.takeIf { it.isNotBlank() }
        if (directDoc != null || !fallbackToEnclosingClass) return directDoc
        val enclosingClass = PsiTreeUtil.getParentOfType(component ?: elementAtOffset, DartClass::class.java, false)
        return enclosingClass?.let { DartDocUtil.getDocumentationText(it) }?.takeIf { it.isNotBlank() }
    }

    private fun extractRawDocumentationText(documentation: Either<String, MarkupContent>?): String? {
        if (documentation == null) return null
        val raw = if (documentation.isLeft) documentation.left else documentation.right?.value
        return raw?.takeIf { it.isNotBlank() }
    }

    private fun normalizeCompletionDocumentation(item: CompletionItem) {
        val rawDoc = extractRawDocumentationText(item.documentation) ?: return
        val trimmed = rawDoc.trimStart()
        val markdown = if (trimmed.startsWith("```")) {
            rawDoc
        } else {
            val signature = buildCompletionItemSignature(item)
            if (signature != null) {
                "```dart\n$signature\n```\n\n---\n$trimmed"
            } else {
                rawDoc
            }
        }
        item.documentation = Either.forRight(MarkupContent(MarkupKind.MARKDOWN, markdown))
    }

    private fun buildCompletionItemSignature(item: CompletionItem): String? {
        val label = item.label?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val detail = item.detail?.trim()?.takeIf { it.isNotEmpty() }
        return when (item.kind) {
            CompletionItemKind.Class -> "class $label"
            CompletionItemKind.Enum -> "enum $label"
            CompletionItemKind.Constructor -> when {
                detail == null -> "$label()"
                detail.startsWith("(") -> "$label$detail"
                else -> detail
            }
            CompletionItemKind.Function, CompletionItemKind.Method -> when {
                detail == null -> null
                detail.startsWith("(") -> "$label$detail"
                else -> detail
            }
            CompletionItemKind.Field, CompletionItemKind.Property,
            CompletionItemKind.Variable, CompletionItemKind.Constant -> when {
                detail == null -> null
                detail.startsWith("package:") || detail.startsWith("dart:") || detail.startsWith("file:") -> null
                detail.contains(label) -> detail
                else -> "$detail $label"
            }
            else -> null
        }
    }

    private fun inspectHoverNamedArg(params: HoverParams): HoverNamedArgInspection {
        val uri = params.textDocument?.uri
            ?: return HoverNamedArgInspection(params, null, -1, null)
        val position = params.position
            ?: return HoverNamedArgInspection(params, null, -1, null)
        val vFile = resolveVirtualFile(uri)
            ?: return HoverNamedArgInspection(params, null, -1, null)

        return runReadAction {
            val document = FileDocumentManager.getInstance().getDocument(vFile)
                ?: return@runReadAction HoverNamedArgInspection(params, null, -1, null)
            val psiFile = PsiManager.getInstance(project).findFile(vFile)
                ?: return@runReadAction HoverNamedArgInspection(params, null, -1, null)
            val offset = getOffsetInDocument(document, DartLspPosition(position.line, position.character))
                ?: return@runReadAction HoverNamedArgInspection(params, null, -1, null)

            val namedParamExpr = DartDocUtil.findNamedArgIdentifierAtCaret(psiFile, offset)
            if (namedParamExpr != null) {
                val startOffset = namedParamExpr.textRange.startOffset
                val line = document.getLineNumber(startOffset)
                val character = startOffset - document.getLineStartOffset(line)
                val redirectedParams = HoverParams(params.textDocument, Position(line, character))
                return@runReadAction HoverNamedArgInspection(
                    effectiveParams = redirectedParams,
                    fallbackFile = vFile,
                    fallbackOffset = namedParamExpr.textRange.endOffset,
                    fallbackParamName = namedParamExpr.text.trim(),
                )
            }

            val bareArgRef = DartDocUtil.findBareArgumentIdentifierAtCaret(psiFile, offset)
            if (bareArgRef != null) {
                return@runReadAction HoverNamedArgInspection(
                    effectiveParams = params,
                    fallbackFile = vFile,
                    fallbackOffset = bareArgRef.textRange.endOffset,
                    fallbackParamName = bareArgRef.text.trim(),
                )
            }

            HoverNamedArgInspection(params, null, -1, null)
        }
    }

    private fun isInvalidTypeHover(hover: Hover): Boolean {
        val contents = hover.contents ?: return true
        val text = if (contents.isRight) {
            contents.right?.value
        } else {
            contents.left?.joinToString("\n") { either ->
                if (either.isLeft) either.left else either.right?.value.orEmpty()
            }
        }?.trim() ?: return true

        if (text.isEmpty()) return true
        val normalized = text.removePrefix("Type:").trim().trim('`').trim()
        return normalized == "InvalidType"
    }

    private fun buildNamedArgHover(vFile: VirtualFile, offset: Int, targetName: String): Hover? {
        val modStamp = runReadAction {
            FileDocumentManager.getInstance().getDocument(vFile)?.modificationStamp
        } ?: return null
        val suggestions = fetchSuggestions2Cached(vFile, offset, modStamp)
        val suggestion = findNamedArgSuggestion(suggestions, targetName) ?: return null
        val psiDetails = suggestion.element?.location?.let { location ->
            runReadAction { resolvePsiNamedArgDetails(location, suggestion.relevance) }
        }
        val markdown = buildNamedArgMarkdown(null, suggestion, targetName, psiDetails) ?: return null
        return Hover(MarkupContent(MarkupKind.MARKDOWN, markdown))
    }

    private fun resolvePsiNamedArgDetails(location: DasLocation, relevance: Int): PsiNamedArgDetails? {
        val filePathOrUri = location.file ?: return null
        val targetFile = resolveVirtualFile(filePathOrUri) ?: return null

        val psiFile = PsiManager.getInstance(project).findFile(targetFile) ?: return null
        val convertedOffset = das.getConvertedOffset(targetFile, location.offset)
        val elementAtOffset = psiFile.findElementAt(convertedOffset)

        val fieldFormalParam = PsiTreeUtil.getParentOfType(elementAtOffset, DartFieldFormalParameter::class.java, false)
        val normalParam = PsiTreeUtil.getParentOfType(elementAtOffset, DartNormalFormalParameter::class.java, false)
        val isRequired = fieldFormalParam?.node?.findChildByType(DartTokenTypes.REQUIRED) != null ||
            normalParam?.node?.findChildByType(DartTokenTypes.REQUIRED) != null ||
            normalParam?.simpleFormalParameter?.node?.findChildByType(DartTokenTypes.REQUIRED) != null ||
            normalParam?.functionFormalParameter?.node?.findChildByType(DartTokenTypes.REQUIRED) != null

        val resolvedPsi = DartLookupObject(project, location, relevance).findPsiElement()
        val resolvedComponent = DartDocUtil.findDartComponent(resolvedPsi)
        val containingClass = (resolvedComponent?.let { PsiTreeUtil.getParentOfType(it, DartClass::class.java) }
            ?: PsiTreeUtil.getParentOfType(elementAtOffset, DartClass::class.java))?.name
        val docText = resolvedComponent?.let { DartDocUtil.getDocumentationText(it) }

        return PsiNamedArgDetails(isRequired = isRequired, containingClass = containingClass, docText = docText)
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

    private fun buildNamedArgMarkdown(
        itemDetail: String?,
        suggestion: CompletionSuggestion?,
        targetName: String,
        psiDetails: PsiNamedArgDetails?,
    ): String? {
        val paramName = suggestion?.parameterName?.takeIf { it.isNotBlank() } ?: targetName
        val typeStr = suggestion?.parameterType?.takeIf { it.isNotBlank() }
            ?: suggestion?.element?.returnType?.takeIf { it.isNotBlank() }
            ?: itemDetail?.takeIf { it.isNotBlank() }
        val docText = suggestion?.docComplete?.takeIf { it.isNotBlank() }
            ?: suggestion?.docSummary?.takeIf { it.isNotBlank() }
            ?: psiDetails?.docText?.takeIf { it.isNotBlank() }

        if (typeStr == null && docText == null && psiDetails == null) return null

        val requiredPrefix = if (psiDetails?.isRequired == true) "required " else ""
        val signature = if (typeStr != null) "{$requiredPrefix$typeStr $paramName}" else "{$requiredPrefix$paramName}"

        return buildString {
            append("```dart\n")
            append(signature)
            append("\n```")
            if (!psiDetails?.containingClass.isNullOrBlank()) {
                append("\nDeclared in `")
                append(psiDetails.containingClass)
                append("`.")
            }
            if (docText != null) {
                append("\n\n---\n")
                append(docText)
            }
        }
    }

    override fun documentHighlight(params: DocumentHighlightParams): CompletableFuture<List<DocumentHighlight>> {
        val type = object : TypeToken<List<DocumentHighlight>>() {}.type
        return forwardRequest<List<DocumentHighlight>>("textDocument/documentHighlight", params, type)
    }

    override fun references(params: ReferenceParams): CompletableFuture<List<Location>> {
        val type = object: TypeToken<List<Location>>() {}.type

        return forwardRequest("textDocument/references", params, type)
    }

    // Unlike the other overrides above, this one must never let its future complete
    // exceptionally: the LSP client's inlay-hint cache awaits this future inside a coroutine
    // without catching exceptions, so a DAS error (e.g. FileNotAnalyzed) would otherwise
    // surface as an uncaught IDE error instead of simply showing no hints.
    override fun inlayHint(params: InlayHintParams): CompletableFuture<List<InlayHint>> {
        val type = object : TypeToken<List<InlayHint>>() {}.type
        return forwardRequest<List<InlayHint>>("textDocument/inlayHint", params, type)
            .handle { hints, error ->
                if (error != null) {
                    logger.info("textDocument/inlayHint failed: ${error.message}")
                    emptyList()
                } else {
                    hints ?: emptyList()
                }
            }
    }

    override fun semanticTokensFull(params: SemanticTokensParams): CompletableFuture<SemanticTokens> {
        return forwardRequest("textDocument/semanticTokens/full", params, SemanticTokens::class.java).exceptionally { e ->
            logger.debug("textDocument/semanticTokens/full failed: ${e.message}")
            null
        }
    }

    override fun getSuper(params: TextDocumentPositionParams): CompletableFuture<Location?> {
        return forwardRequest("dart/textDocument/super", params, Location::class.java as Type)
    }

    override fun formatting(params: DocumentFormattingParams): CompletableFuture<List<TextEdit>> {
        return forwardRequest("textDocument/formatting", params, TEXT_EDIT_LIST_TYPE)
    }

    override fun rangeFormatting(params: DocumentRangeFormattingParams): CompletableFuture<List<TextEdit>> {
        return forwardRequest("textDocument/rangeFormatting", params, TEXT_EDIT_LIST_TYPE)
    }

    override fun diagnosticServer(): CompletableFuture<DiagnosticServerResult> {
        return forwardRequest("dart/diagnosticServer", null, DiagnosticServerResult::class.java)
    }

    override fun connectToDtd(params: ConnectToDtdParams): CompletableFuture<Any> {
        return forwardRequest("dart/connectToDtd", params, Any::class.java).exceptionally { e ->
            val cause = e.cause ?: e
            // Ignore ServerErrorCodes.stateError (-32015: "Server is already connected to DTD"),
            // which can occur if the LSP bridge restarts while the underlying DAS process stays alive.
            if (cause is ResponseErrorException && cause.responseError?.code == -32015) {
                logger.debug("DAS is already connected to DTD: ${cause.responseError.message}")
                null
            } else {
                throw if (e is RuntimeException) e else RuntimeException(e)
            }
        }
    }

    override fun reanalyze(): CompletableFuture<Any> {
        return forwardRequest("dart/reanalyze", null, Any::class.java)
    }

    // Note: We advertise codeActionLiteralSupport in server.setClientCapabilities (see DartAnalysisServerService.buildLspCapabilities)
    // so DAS is guaranteed to return List<CodeAction> for textDocument/codeAction.
    override fun codeAction(params: CodeActionParams): CompletableFuture<List<Either<Command, CodeAction>>> {
        val responseType = object : TypeToken<List<CodeAction>>() {}.type
        return forwardRequest<List<CodeAction>>("textDocument/codeAction", params, responseType).thenApply { actions ->
            actions?.map { Either.forRight<Command, CodeAction>(it) } ?: emptyList()
        }
    }

    override fun documentSymbol(
        params: DocumentSymbolParams
    ): CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> {
        val type = object: TypeToken<List<DocumentSymbol>>() {}.type
        return forwardRequest<List<DocumentSymbol>>("textDocument/documentSymbol", params, type).thenApply { symbols ->
            symbols?.map { Either.forRight<SymbolInformation, DocumentSymbol>(it) } ?: emptyList()
        }
    }

    override fun signatureHelp(params: SignatureHelpParams): CompletableFuture<SignatureHelp> {
        return forwardRequest("textDocument/signatureHelp", params, SignatureHelp::class.java)
    }

    // Implement other TextDocumentService methods as needed, returning unsupported or forwarding.
    
    override fun didOpen(params: DidOpenTextDocumentParams) {
        // Ignored. Document synchronization is handled by the legacy DartAnalysisServerService.
    }

    override fun didChange(params: DidChangeTextDocumentParams) {
        // Ignored. Document synchronization is handled by the legacy DartAnalysisServerService.
    }

    override fun didClose(params: DidCloseTextDocumentParams) {
        // Ignored. Document synchronization is handled by the legacy DartAnalysisServerService.
    }

    override fun didSave(params: DidSaveTextDocumentParams) {
        // Ignored. Document synchronization is handled by the legacy DartAnalysisServerService.
    }

    // --- WorkspaceService Implementation ---

    override fun willRenameFiles(params: RenameFilesParams): CompletableFuture<WorkspaceEdit> {
        return forwardRequest("workspace/willRenameFiles", params, WorkspaceEdit::class.java)
    }

    override fun executeCommand(params: ExecuteCommandParams): CompletableFuture<Any> {
        return forwardRequest("workspace/executeCommand", params, Any::class.java)
    }

    override fun didChangeConfiguration(params: DidChangeConfigurationParams) {
        // Ignored. Configuration is managed by the legacy plugin settings.
    }

    override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {
        // Ignored. File watching is handled by the legacy plugin.
    }

    // --- Type Hierarchy ---

    override fun prepareTypeHierarchy(params: TypeHierarchyPrepareParams): CompletableFuture<List<TypeHierarchyItem>> {
        val type = object : TypeToken<List<TypeHierarchyItem>>() {}.type
        return forwardRequest("textDocument/prepareTypeHierarchy", params, type)
    }

    override fun typeHierarchySupertypes(params: TypeHierarchySupertypesParams): CompletableFuture<List<TypeHierarchyItem>> {
        val type = object : TypeToken<List<TypeHierarchyItem>>() {}.type
        return forwardRequest("typeHierarchy/supertypes", params, type)
    }

    override fun typeHierarchySubtypes(params: TypeHierarchySubtypesParams): CompletableFuture<List<TypeHierarchyItem>> {
        val type = object : TypeToken<List<TypeHierarchyItem>>() {}.type
        return forwardRequest("typeHierarchy/subtypes", params, type)
    }

    // --- Call Hierarchy ---

    override fun prepareCallHierarchy(params: CallHierarchyPrepareParams): CompletableFuture<List<CallHierarchyItem>> {
        val type = object : TypeToken<List<CallHierarchyItem>>() {}.type
        return forwardRequest("textDocument/prepareCallHierarchy", params, type)
    }

    override fun callHierarchyIncomingCalls(params: CallHierarchyIncomingCallsParams): CompletableFuture<List<CallHierarchyIncomingCall>> {
        val type = object : TypeToken<List<CallHierarchyIncomingCall>>() {}.type
        return forwardRequest("callHierarchy/incomingCalls", params, type)
    }

    override fun callHierarchyOutgoingCalls(params: CallHierarchyOutgoingCallsParams): CompletableFuture<List<CallHierarchyOutgoingCall>> {
        val type = object : TypeToken<List<CallHierarchyOutgoingCall>>() {}.type
        return forwardRequest("callHierarchy/outgoingCalls", params, type)
    }


    // --- Helper Methods for Forwarding ---

    /**
     * Forwards an LSP request to the legacy DAS.
     *
     * It wraps the LSP request in a legacy DAS `lsp.handle` request.
     * We register a [PendingRequest] associated with the [legacyId] so that when DAS returns
     * the response, we can match it, extract the inner LSP response payload, and complete the future.
     *
     * Note: We use the same [legacyId] for both the outer legacy request and the inner LSP request
     * to simplify tracking and matching.
     */
    private fun <T> forwardRequest(method: String, params: Any?, responseClass: Class<T>): CompletableFuture<T> {
        return forwardRequest(method, params, responseClass as Type)
    }

    private fun <T> forwardRequest(method: String, params: Any?, responseType: Type): CompletableFuture<T> {
        if (stopped.get()) {
            return CompletableFuture.failedFuture(shuttingDownException())
        }
        val future = CompletableFuture<T>()
        val ready = if (das.isServerProcessActive) {
            true
        } else {
            runCatching { runReadAction { das.serverReadyForRequest() } }.getOrDefault(false)
        }
        if (!ready) {
            future.completeExceptionally(ResponseErrorException(ResponseError(-32001, "Dart Analysis Server is not ready", null)))
            return future
        }

        ApplicationManagerEx.getApplicationEx().tryRunReadAction {
            das.updateFilesContent()
        }

        val legacyId = das.generateUniqueId()
        if (legacyId == null) {
            future.completeExceptionally(ResponseErrorException(ResponseError(-32001, "Failed to generate request ID", null)))
            return future
        }
        
        val pending = PendingRequest(future, responseType)
        pendingRequests[legacyId] = pending
        future.whenComplete { _, _ ->
            pendingRequests.remove(legacyId, pending)
        }
        if (stopped.get()) {
            pendingRequests.remove(legacyId, pending)
            future.completeExceptionally(shuttingDownException())
            return future
        }

        val lspRequest = JsonObject().apply {
            addProperty("jsonrpc", JSONRPC_VERSION)
            addProperty("id", legacyId)
            addProperty("method", method)
            if (params != null && params != Unit) {
                add("params", GSON.toJsonTree(params))
            }
        }

        val legacyRequest = JsonObject().apply {
            addProperty("id", legacyId)
            addProperty("method", "lsp.handle")
            add("params", JsonObject().apply {
                add("lspMessage", lspRequest)
            })
        }

        try {
            das.sendRequest(legacyId, legacyRequest)
        } catch (e: Exception) {
            logger.error("Failed to send request to DAS for method: $method", e)
            pendingRequests.remove(legacyId)
            future.completeExceptionally(e)
        }

        return future
    }

    /**
     * Forwards an LSP notification to the legacy DAS.
     *
     * It wraps the LSP notification in a legacy `lsp.notification` notification - the same envelope
     * the server uses for the notifications it sends to us, see [forwardNotificationToClient].
     * An `lsp.handle` request would not do: that is a legacy request, and the server answers every
     * request, while an LSP notification has no response to answer with.
     *
     * Returns whether the notification was handed to the analysis server. A notification is not
     * answered, so that is as much as the caller can be told - and it has to be told, because a
     * caller that tracks what the server knows would otherwise wait forever for an effect that
     * never comes.
     */
    internal fun forwardNotification(method: String, params: Any): Boolean {
        if (stopped.get()) { return false }
        val lspNotification = JsonObject().apply {
            addProperty("jsonrpc", JSONRPC_VERSION)
            addProperty("method", method)
            add("params", GSON.toJsonTree(params))
        }

        val legacyNotification = JsonObject().apply {
            addProperty("event", LSP_NOTIFICATION_EVENT)
            add("params", JsonObject().apply {
                add(LSP_NOTIFICATION_KEY, lspNotification)
            })
        }

        return try {
            // A server that is going away is not a plugin bug, so this must not be logged as an
            // error: that raises an IDE fatal-error notification in internal and EAP builds.
            das.sendNotification(legacyNotification).also {
                if (!it) logger.warn("No analysis server to send the notification to: $legacyNotification")
            }
        } catch (e: Exception) {
            logger.warn("Failed to send notification to DAS for method: $method", e)
            false
        }
    }

    // Helper class to store pending request info.
    private inner class PendingRequest<T>(val future: CompletableFuture<T>, val responseType: Type) {
        fun complete(resultPayload: JsonElement?) {
            if (resultPayload == null || resultPayload.isJsonNull) {
                future.complete(null)
                return
            }
            try {
                val result: T = GSON.fromJson(resultPayload, responseType)
                future.complete(result)
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }

        fun completeExceptionally(error: JsonObject) {
            val code = error.get("code")?.asInt ?: -32603
            val message = error.get("message")?.asString ?: "Unknown error"
            future.completeExceptionally(ResponseErrorException(ResponseError(code, message, null)))
        }
    }
}

