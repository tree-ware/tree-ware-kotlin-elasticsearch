package org.treeWare.elasticsearch.testutil

import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.CreateOperation
import co.elastic.clients.elasticsearch.core.bulk.IndexOperation
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.elasticsearch.indices.CreateIndexResponse
import co.elastic.clients.elasticsearch.indices.DeleteIndexRequest
import co.elastic.clients.elasticsearch.indices.DeleteIndexResponse
import co.elastic.clients.elasticsearch.indices.RefreshRequest
import co.elastic.clients.elasticsearch.indices.RefreshResponse
import co.elastic.clients.json.JsonData
import co.elastic.clients.json.JsonpMapper
import co.elastic.clients.json.SimpleJsonpMapper
import co.elastic.clients.transport.ElasticsearchTransport
import co.elastic.clients.transport.Endpoint
import co.elastic.clients.transport.TransportOptions
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * Stateful in-memory fake of [ElasticsearchTransport] for property-based tests.
 *
 * Unlike [FakeElasticsearchTransport] (canned answers, no state), this transport
 * applies bulk operations to an in-memory document store and answers searches
 * from that store:
 * - create-index requests are recorded in [indices] and acknowledged.
 * - delete-index requests drop the indices and their documents, and are acknowledged.
 * - refresh requests are no-ops (the store is always visible) and report success.
 * - bulk `index` operations put the full source, `update` operations deep-merge
 * the partial source into the stored document, `delete` operations remove it.
 * Updating or deleting a missing document yields a `404` item (mirroring
 * Elasticsearch; there is no upsert support because tree-ware never sends it).
 * - search requests return every stored document as a hit (no `query_string`
 * evaluation: `query_string` semantics stay covered by live
 * `SetGetIntegrationProperties`).
 */
class InMemoryElasticsearchTransport : ElasticsearchTransport {
    val requests = mutableListOf<Any?>()
    val indices = mutableSetOf<String>()
    val documents = mutableMapOf<Pair<String, String>, Map<String, Any?>>()

    override fun <RequestT, ResponseT, ErrorT> performRequest(
        request: RequestT,
        endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
        options: TransportOptions?
    ): ResponseT {
        requests.add(request)
        if (request is CreateIndexRequest) {
            indices.add(request.index())
            @Suppress("UNCHECKED_CAST")
            return CreateIndexResponse.of {
                it.index(request.index()).acknowledged(true).shardsAcknowledged(true)
            } as ResponseT
        }
        if (request is DeleteIndexRequest) {
            request.index().forEach { index ->
                indices.remove(index)
                documents.keys.removeIf { (documentIndex, _) -> documentIndex == index }
            }
            @Suppress("UNCHECKED_CAST")
            return DeleteIndexResponse.of { it.acknowledged(true) } as ResponseT
        }
        if (request is RefreshRequest) {
            @Suppress("UNCHECKED_CAST")
            return RefreshResponse.of { builder ->
                builder.shards { shards ->
                    shards.total(1).successful(1).failed(0)
                    shards
                }
            } as ResponseT
        }
        if (request is BulkRequest) {
            @Suppress("UNCHECKED_CAST")
            return applyBulk(request) as ResponseT
        }
        if (request is SearchRequest) {
            @Suppress("UNCHECKED_CAST")
            return searchResponse(documents.map { (key, source) -> searchHit(key.first, key.second, source) }) as ResponseT
        }
        throw UnsupportedOperationException(
            "InMemoryElasticsearchTransport supports only index-management, bulk and search requests, got: $request"
        )
    }

    private fun applyBulk(request: BulkRequest): BulkResponse {
        val items = request.operations().map { operation ->
            val key = operation.operationIndex() to operation.operationId()
            when (operation._kind()) {
                BulkOperation.Kind.Index -> {
                    documents[key] = operation.fullDocument().toMap()
                    operation.toSuccessItem()
                }
                BulkOperation.Kind.Create -> {
                    documents[key] = operation.fullDocument().toMap()
                    operation.toSuccessItem()
                }
                BulkOperation.Kind.Update -> {
                    val stored = documents[key] ?: return@map notFoundItem(operation)
                    documents[key] = mergeMaps(stored, operation.updateDocument().toMap())
                    operation.toSuccessItem()
                }
                BulkOperation.Kind.Delete ->
                    if (documents.remove(key) == null) notFoundItem(operation)
                    else operation.toSuccessItem()
            }
        }
        return BulkResponse.of { builder ->
            builder.errors(items.any { it.status() >= 400 }).took(1L)
            builder.items(items)
        }
    }

    override fun <RequestT, ResponseT, ErrorT> performRequestAsync(
        request: RequestT,
        endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
        options: TransportOptions?
    ): CompletableFuture<ResponseT> {
        return try {
            CompletableFuture.completedFuture(performRequest(request, endpoint, options))
        } catch (e: Exception) {
            CompletableFuture.failedFuture(e)
        }
    }

    override fun jsonpMapper(): JsonpMapper = SimpleJsonpMapper()

    override fun options(): TransportOptions = object : TransportOptions {
        override fun headers(): Collection<Map.Entry<String, String>> = emptyList()
        override fun queryParameters(): Map<String, String> = emptyMap()
        override fun onWarnings(): Function<List<String>, Boolean>? = null
        override fun updateToken(token: String?) {}
        override fun keepResponseBodyOnException(): Boolean = false
        override fun toBuilder(): TransportOptions.Builder = throw UnsupportedOperationException()
    }

    override fun close() {}
}

/** A `404` bulk item for an update/delete of a missing document. */
private fun notFoundItem(operation: BulkOperation): BulkResponseItem = BulkResponseItem.of { item ->
    item.operationType(operation.operationType())
        .index(operation.operationIndex())
        .id(operation.operationId())
        .status(404)
        .error { error ->
            error.type("document_missing_exception")
                .reason("[${operation.operationId()}]: document missing")
        }
    item
}

/**
 * Deep-merges [partial] into [stored] (mirroring the update API): nested maps
 * merge recursively, everything else (including lists) is replaced wholesale.
 */
private fun mergeMaps(stored: Map<String, Any?>, partial: Map<String, Any?>): Map<String, Any?> {
    val merged = stored.toMutableMap()
    partial.forEach { (key, value) ->
        val existing = merged[key]
        @Suppress("UNCHECKED_CAST")
        merged[key] =
            if (value is Map<*, *> && existing is Map<*, *>) mergeMaps(
                existing as Map<String, Any?>,
                value as Map<String, Any?>
            )
            else value
    }
    return merged
}

private fun BulkOperation.fullDocument(): JsonData = when (_kind()) {
    BulkOperation.Kind.Index -> (_get() as IndexOperation<*>).document() as? JsonData
        ?: error("Index operation without document")
    BulkOperation.Kind.Create -> (_get() as CreateOperation<*>).document() as? JsonData
        ?: error("Create operation without document")
    else -> error("Not a full-document operation: ${_kind()}")
}

private val objectMapper = ObjectMapper()

private fun JsonData.toMap(): Map<String, Any?> {
    @Suppress("UNCHECKED_CAST")
    return objectMapper.readValue(this.toJson().toString(), Map::class.java) as Map<String, Any?>
}
