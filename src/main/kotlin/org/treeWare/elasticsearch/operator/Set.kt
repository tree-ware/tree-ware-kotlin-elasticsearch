package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.bulk.UpdateOperation
import co.elastic.clients.json.JsonData
import com.fasterxml.jackson.databind.ObjectMapper
import org.lighthousegames.logging.logging
import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.elasticsearch.document.DocumentOperation.Create
import org.treeWare.elasticsearch.document.DocumentOperation.Delete
import org.treeWare.elasticsearch.document.DocumentOperation.Update
import org.treeWare.model.core.EntityModel
import org.treeWare.model.operator.ElementModelError
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate
import java.io.IOException

private val logger = logging()
private val sourceMapper = ObjectMapper()

/**
 * Writes a set-model to Elasticsearch with a single `_bulk` request,
 * mirroring MySQL `set` (which issues all set-commands over one connection).
 *
 * Document operations come from [createDocumentRequests]: one per entity
 * instance, with the document `_id` set to the entity path. They arrive
 * ordered (deletes before creates and updates); creates and updates keep
 * model-traversal order.
 *
 * - A model with no set-aux values produces no operations: returns
 * [Response.Success] without issuing any request.
 * - Per-item failures are reported as [Response.ErrorList] (the Elasticsearch
 * analog of `issueCommands` error mapping): [ErrorCode.CLIENT_ERROR] for 4xx
 * item statuses, [ErrorCode.SERVER_ERROR] if any item has a 5xx status (items
 * fail independently, so 4xx and 5xx can mix in one response). There is no
 * commit/rollback analog: successful items stay indexed even when others fail.
 * - Request-level failures are returned, not thrown: an [ElasticsearchException]
 * maps by its HTTP status (4xx → [ErrorCode.CLIENT_ERROR], 5xx →
 * [ErrorCode.SERVER_ERROR]) and a transport [IOException] maps to
 * [ErrorCode.SERVER_ERROR]. This differs from MySQL `set`, where connection
 * failures propagate as exceptions.
 *
 * @param model The set-model (with `set` aux values) to be stored in Elasticsearch.
 * @param client Elasticsearch client used to issue the bulk request.
 * @param logRequests When true, each bulk operation is logged before it is issued.
 * @param setEntityDelegates Single-value entity delegates (e.g. geo-point).
 * @throws IllegalStateException if document-request generation fails.
 */
fun set(
    model: EntityModel,
    client: ElasticsearchClient,
    logRequests: Boolean = false,
    setEntityDelegates: EntityDelegateRegistry<SetEntityDelegate>? = null
): Response {
    val operations = createDocumentRequests(model, setEntityDelegates)
    if (operations.isEmpty()) return Response.Success
    val bulkRequest = toBulkRequest(operations)
    if (logRequests) operations.forEach { logger.info { "Bulk operation: ${describeOperation(it)}" } }
    try {
        val bulkResponse = client.bulk(bulkRequest)
        return toSetResponse(operations, bulkResponse)
    } catch (e: ElasticsearchException) {
        val status = e.status()
        logger.error { "Bulk request failed with status $status" }
        val reason = e.error()?.reason()?.takeIf { it.isNotBlank() } ?: "status $status"
        return bulkRequestError(status, reason)
    } catch (e: IOException) {
        logger.error { "Exception for bulk request with ${operations.size} operations" }
        val reason = e.message?.takeIf { it.isNotBlank() } ?: "transport error"
        return bulkRequestError(null, reason)
    }
}

/**
 * Builds a `_bulk` request from document operations, preserving their order.
 * Pure request generation with no client interaction (unit-testable).
 */
internal fun toBulkRequest(operations: List<DocumentOperation>): BulkRequest =
    BulkRequest.of { builder ->
        builder.operations(operations.map { toBulkOperation(it) })
        builder
    }

/** Maps a single document operation to its `_bulk` operation (`_id` is always the entity path). */
internal fun toBulkOperation(operation: DocumentOperation): BulkOperation = when (operation) {
    // `index` (not `create`) so that rewrites are idempotent: it creates or fully replaces the document.
    is Create -> BulkOperation.of { builder ->
        builder.index { index ->
            index.index(operation.index).id(operation.entityPath).document(toJsonData(operation.source))
        }
    }
    // Partial source is merged into the existing document, never replacing it.
    is Update -> BulkOperation.of { builder ->
        builder.update(
            UpdateOperation.of<JsonData, JsonData> { update ->
                update.index(operation.index).id(operation.entityPath)
                    .action { action -> action.doc(toJsonData(operation.partialSource)) }
            }
        )
    }
    is Delete -> BulkOperation.of { builder ->
        builder.delete { delete -> delete.index(operation.index).id(operation.entityPath) }
    }
}

private fun toSetResponse(operations: List<DocumentOperation>, bulkResponse: BulkResponse): Response {
    if (!bulkResponse.errors()) return Response.Success
    val failures = bulkResponse.items().mapIndexedNotNull { index, item ->
        val cause = item.error()
        val status = item.status()
        // A failed item always carries an error cause; the status check is a backstop.
        if (cause == null && status < 400) return@mapIndexedNotNull null
        val reason = cause?.reason()?.takeIf { it.isNotBlank() } ?: "status $status"
        // `_id` is the entity path, so item ids already identify the failed instances.
        val path = item.id() ?: operations.getOrNull(index)?.entityPath.orEmpty()
        val action = item.operationType()?.jsonValue() ?: "bulk"
        status to ElementModelError(path, "unable to $action: $reason")
    }
    if (failures.isEmpty()) return Response.Success
    // Items in one bulk response fail independently, so 4xx and 5xx failures
    // can mix; any server-side failure dominates the response code.
    val errorCode =
        if (failures.any { (status, _) -> errorCodeForStatus(status) == ErrorCode.SERVER_ERROR }) ErrorCode.SERVER_ERROR
        else ErrorCode.CLIENT_ERROR
    return Response.ErrorList(errorCode, failures.map { (_, error) -> error })
}

/** Maps an HTTP status to [ErrorCode] (4xx are client errors, 5xx are server errors). */
private fun errorCodeForStatus(status: Int): ErrorCode =
    if (status in 500..599) ErrorCode.SERVER_ERROR else ErrorCode.CLIENT_ERROR

/**
 * Builds the response for a request-level bulk failure (an [ElasticsearchException]
 * with the given HTTP status, or a transport failure with a null status).
 * The failure is not tied to one entity instance, so the error path is empty.
 */
private fun bulkRequestError(status: Int?, reason: String): Response.ErrorList {
    val errorCode = if (status == null) ErrorCode.SERVER_ERROR else errorCodeForStatus(status)
    return Response.ErrorList(errorCode, listOf(ElementModelError("", "unable to bulk: $reason")))
}

/** Serializes a document source map to client-native JSON (mapper-independent at issue time). */
private fun toJsonData(source: Map<String, Any?>): JsonData =
    JsonData.fromJson(sourceMapper.writeValueAsString(source))

private fun describeOperation(operation: DocumentOperation): String = when (operation) {
    is Create -> "index index=${operation.index} id=${operation.entityPath}"
    is Update -> "update index=${operation.index} id=${operation.entityPath}"
    is Delete -> "delete index=${operation.index} id=${operation.entityPath}"
}
